package com.heshan.tvsraider

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.util.UUID

internal object RaiderData {
    data class Record(
        val kind: String, val date: LocalDate, val note: String, val litres: Double,
        val amount: Double, val nextService: LocalDate? = null, val id: String = UUID.randomUUID().toString()
    )

    fun records(context: Context): List<Record> {
        val db = RideDb.get(context)
        return db.rawQuery("SELECT kind,date,note,litres,amount,next_service,id FROM bike_records ORDER BY date DESC, rowid DESC", null)
            .use { rows ->
                buildList {
                    while (rows.moveToNext()) add(Record(
                        rows.getString(0), LocalDate.parse(rows.getString(1)), rows.getString(2),
                        rows.getDouble(3), rows.getDouble(4),
                        rows.getString(5).takeIf(String::isNotEmpty)?.let(LocalDate::parse), rows.getString(6)
                    ))
                }
            }
    }

    fun add(context: Context, record: Record) = insert(RideDb.get(context), record)

    fun remove(context: Context, id: String) {
        RideDb.get(context).delete("bike_records", "id=?", arrayOf(id))
    }

    fun clearRecords(context: Context) {
        RideDb.get(context).delete("bike_records", null, null)
    }

    fun nextService(context: Context): LocalDate? =
        RideDb.get(context).rawQuery(
            "SELECT next_service FROM bike_records WHERE kind='Service' ORDER BY date DESC, rowid DESC LIMIT 1", null
        ).use { row ->
            if (row.moveToFirst()) row.getString(0).takeIf(String::isNotEmpty)?.let(LocalDate::parse)
            else null
        }

    private fun insert(db: SQLiteDatabase, record: Record) {
        require(record.kind == "Fuel" || record.kind == "Service")
        require(record.amount.isFinite() && record.amount >= 0 && record.litres.isFinite() && record.litres >= 0)
        db.insertWithOnConflict("bike_records", null, ContentValues().apply {
            put("id", record.id)
            put("kind", record.kind)
            put("date", record.date.toString())
            put("note", record.note)
            put("litres", record.litres)
            put("amount", record.amount)
            put("next_service", record.nextService?.toString().orEmpty())
        }, SQLiteDatabase.CONFLICT_IGNORE)
    }

    fun backup(context: Context, uri: Uri) {
        val rides = JSONArray()
        RideStore.between(context, 0L, Long.MAX_VALUE).forEach { rides.put(RideStore.toJson(it)) }
        val entries = JSONArray()
        records(context).forEach { r ->
            entries.put(JSONObject().put("id", r.id).put("kind", r.kind).put("date", r.date.toString())
                .put("note", r.note).put("litres", r.litres).put("amount", r.amount)
                .put("nextService", r.nextService?.toString().orEmpty()))
        }
        write(context, uri, JSONObject().put("raiderBackup", 1).put("rides", rides).put("records", entries).toString())
    }

    fun restore(context: Context, uri: Uri) {
        val source = requireNotNull(context.contentResolver.openInputStream(uri))
        val bytes = source.use { input ->
            val buffer = ByteArray(8192)
            val result = java.io.ByteArrayOutputStream()
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                require(result.size() + count <= 20 * 1024 * 1024) { "Backup is too large" }
                result.write(buffer, 0, count)
            }
            result.toByteArray()
        }
        val backup = JSONObject(bytes.toString(Charsets.UTF_8))
        require(backup.getInt("raiderBackup") == 1)
        val rides = backup.getJSONArray("rides")
        val records = backup.getJSONArray("records")
        val db = RideDb.get(context)
        db.beginTransaction()
        try {
            for (i in 0 until rides.length()) {
                val ride = RideStore.fromJson(rides.getJSONObject(i))
                require(ride.start > 0 && ride.end >= ride.start)
                val exists = db.query(RideDb.T, arrayOf("id"), "start_ms=? AND end_ms=?",
                    arrayOf(ride.start.toString(), ride.end.toString()), null, null, null, "1").use { it.moveToFirst() }
                if (!exists) db.insertOrThrow(RideDb.T, null, RideDb.values(ride))
            }
            for (i in 0 until records.length()) {
                val r = records.getJSONObject(i)
                insert(db, Record(r.getString("kind"), LocalDate.parse(r.getString("date")), r.getString("note"),
                    r.getDouble("litres"), r.getDouble("amount"),
                    r.optString("nextService").takeIf(String::isNotEmpty)?.let(LocalDate::parse), r.getString("id")))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun exportCsv(context: Context, uri: Uri) {
        val csv = buildString {
            appendLine("type,date,note,litres,amount,distance_km,duration_ms")
            records(context).forEach { r ->
                val note = r.note.replace("\"", "\"\"").let {
                    if (it.trimStart().firstOrNull() in listOf('=', '+', '-', '@')) "'$it" else it
                }
                appendLine("${r.kind},${r.date},\"$note\",${r.litres},${r.amount},,")
            }
            RideStore.between(context, 0L, Long.MAX_VALUE).forEach {
                appendLine("Ride,${java.time.Instant.ofEpochMilli(it.start)},,,,${it.km()},${it.durationMs()}")
            }
        }
        write(context, uri, csv)
    }

    private fun write(context: Context, uri: Uri, value: String) {
        requireNotNull(context.contentResolver.openOutputStream(uri, "wt"))
            .bufferedWriter(Charsets.UTF_8).use { it.write(value) }
    }
}
