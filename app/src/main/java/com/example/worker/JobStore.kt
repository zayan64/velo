package com.example.worker

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.util.UUID

object JobStore {
    private fun dir(c: Context) = File(c.noBackupFilesDir, "jobs").apply { mkdirs() }

    fun save(c: Context, job: JSONObject): String =
        UUID.randomUUID().toString().also { File(dir(c), it).writeText(job.toString()) }

    fun load(c: Context, id: String): JSONObject = JSONObject(File(dir(c), id).readText())

    fun delete(c: Context, id: String) {
        runCatching { File(dir(c), id).delete() }
    }
}
