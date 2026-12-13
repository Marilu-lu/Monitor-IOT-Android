package com.example.monitoriot

import android.content.Context
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.google.android.gms.tasks.Tasks
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import java.util.concurrent.TimeUnit

/** Sends readings kept in SQLite to this installation's authenticated Firestore path. */
class FirebaseSyncWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        val app = FirebaseApp.getApps(applicationContext).firstOrNull() ?: return Result.retry()
        val localDb = MainActivity.ReadingDb(applicationContext)
        return try {
            val auth = FirebaseAuth.getInstance(app)
            if (auth.currentUser == null) {
                Tasks.await(auth.signInAnonymously(), 30, TimeUnit.SECONDS)
            }
            val uid = auth.currentUser?.uid ?: return Result.retry()
            val firestore = FirebaseFirestore.getInstance(app)

            while (!isStopped) {
                val rows = localDb.pendingSync(limit = 100)
                if (rows.isEmpty()) return Result.success()
                for (row in rows) {
                    if (isStopped) return Result.retry()
                    val data = hashMapOf<String, Any>(
                        "timestamp" to row.timestamp,
                        "temperature" to row.temperature,
                        "humidity" to row.humidity,
                        "status" to row.status
                    )
                    Tasks.await(
                        firestore.collection("users").document(uid)
                            .collection("readings").document(row.syncId).set(data),
                        30,
                        TimeUnit.SECONDS
                    )
                    localDb.markSynced(row.id)
                }
            }
            Result.retry()
        } catch (_: Exception) {
            Result.retry()
        } finally {
            localDb.close()
        }
    }
}
