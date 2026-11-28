package com.fieldcapture.app.sync

import android.content.Context
import com.fieldcapture.app.BuildConfig
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/** Back-office address and token. Defaults from local.properties; editable on the Diagnostics screen. */
class SyncSettings(context: Context) {
  private val prefs = context.getSharedPreferences("sync", Context.MODE_PRIVATE)

  var baseUrl: String
    get() = prefs.getString("url", BuildConfig.BACKEND_URL)!!.trimEnd('/')
    set(value) = prefs.edit().putString("url", value.trim().trimEnd('/')).apply()

  var token: String
    get() = prefs.getString("token", BuildConfig.BACKEND_TOKEN)!!
    set(value) = prefs.edit().putString("token", value.trim()).apply()
}

/** Result of one HTTP call: the code (null if it never got a response) and the body text. */
data class HttpResult(val code: Int?, val body: String?, val ioError: String?, val elapsedMs: Long, val bytesSent: Long)

/**
 * Thin OkHttp wrapper. No retries here: retry policy belongs to the outbox (SyncPolicy), which
 * persists attempts across process death and network changes.
 */
class BackendClient(private val baseUrl: () -> String, private val token: () -> String) {
  private val http =
      OkHttpClient.Builder()
          .connectTimeout(10, TimeUnit.SECONDS)
          .writeTimeout(60, TimeUnit.SECONDS)
          .readTimeout(30, TimeUnit.SECONDS)
          .build()

  private val json = "application/json".toMediaType()

  fun putJob(jobId: String, body: String): HttpResult =
      call(Request.Builder().url("${baseUrl()}/v1/jobs/$jobId").put(body.toRequestBody(json)), body.length.toLong())

  fun putCapture(captureId: String, metadata: String, image: File?): HttpResult {
    val multipart =
        MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("metadata", metadata)
            .apply { image?.let { addFormDataPart("image", "$captureId.jpg", it.asRequestBody("image/jpeg".toMediaType())) } }
            .build()
    return call(Request.Builder().url("${baseUrl()}/v1/captures/$captureId").put(multipart), metadata.length + (image?.length() ?: 0))
  }

  fun finalize(jobId: String): HttpResult =
      call(Request.Builder().url("${baseUrl()}/v1/jobs/$jobId/finalize").post(ByteArray(0).toRequestBody(null)), 0)

  fun getRecord(jobId: String): HttpResult = call(Request.Builder().url("${baseUrl()}/v1/jobs/$jobId/record").get(), 0)

  fun getMetrics(): HttpResult = call(Request.Builder().url("${baseUrl()}/v1/metrics").get(), 0)

  fun health(): HttpResult = call(Request.Builder().url("${baseUrl()}/healthz").get(), 0)

  private fun call(builder: Request.Builder, bytes: Long): HttpResult {
    val started = System.nanoTime()
    return try {
      http.newCall(builder.header("Authorization", "Bearer ${token()}").build()).execute().use { r: Response ->
        HttpResult(r.code, r.body?.string(), null, (System.nanoTime() - started) / 1_000_000, bytes)
      }
    } catch (e: IOException) {
      HttpResult(null, null, e.javaClass.simpleName + (e.message?.let { ": $it" } ?: ""), (System.nanoTime() - started) / 1_000_000, 0)
    } catch (e: IllegalArgumentException) {
      HttpResult(null, null, "bad backend URL: ${e.message}", 0, 0)
    }
  }
}
