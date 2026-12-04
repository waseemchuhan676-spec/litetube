package com.litetube.app

import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import java.util.concurrent.TimeUnit

/**
 * NewPipeExtractor needs a Downloader implementation; this one is plain
 * OkHttp. Every extractor call runs on Dispatchers.IO in the repository,
 * so this blocking execute() never touches the main thread.
 */
class OkHttpDownloader(
    // v1.13.9: explicit timeouts (connect 15 s, read/write 30 s)
    // instead of OkHttp's 10 s defaults — a slow read on a weak
    // connection used to surface as an instant "network error".
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()
) : Downloader() {

    override fun execute(request: Request): Response {
        val builder = okhttp3.Request.Builder().url(request.url())
        for ((name, values) in request.headers()) {
            for (value in values) {
                builder.addHeader(name, value)
            }
        }
        when (request.httpMethod()) {
            "POST" -> builder.post((request.dataToSend() ?: ByteArray(0)).toRequestBody())
            "HEAD" -> builder.head()
            else -> builder.get()
        }
        client.newCall(builder.build()).execute().use { response ->
            val headers = mutableMapOf<String, List<String>>()
            for (name in response.headers.names()) {
                headers[name] = response.headers.values(name)
            }
            val body = response.body?.string() ?: ""
            return Response(
                response.code,
                response.message,
                headers,
                body,
                response.request.url.toString()
            )
        }
    }
}
