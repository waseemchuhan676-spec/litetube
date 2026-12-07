package com.litetube.app

import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.downloader.Downloader.AsyncCallback
import org.schabi.newpipe.extractor.downloader.CancellableCall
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
                body.toByteArray(),
                response.request.url.toString()
            )
        }
    }

    /**
     * Async execute, required by the PipePipe fork's Downloader
     * (upstream v0.27.1 has only the blocking execute()). Same
     * request building as execute(); the result is delivered to
     * the callback on OkHttp's dispatcher thread.
     */
    override fun executeAsync(request: Request, callback: AsyncCallback): CancellableCall {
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
        val call = client.newCall(builder.build())
        val cancellable = CancellableCall(call)
        call.enqueue(object : okhttp3.Callback {
            override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                // The extractor's await() must only return AFTER the
                // callback has run: it reads the fields the callback
                // assigns (e.g. playerResponse) right after awaiting.
                // Finishing the latch first let the extractor thread
                // win the race and see a null playerResponse every
                // time (MWEB: the synchronous poToken minting delays
                // the player call by seconds, so the other two calls
                // are already finished and give no await padding).
                try {
                    callback.onError(e)
                } finally {
                    cancellable.setFinished()
                }
            }

            override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                response.use {
                    val headers = mutableMapOf<String, List<String>>()
                    for (name in it.headers.names()) {
                        headers[name] = it.headers.values(name)
                    }
                    val body = it.body?.string() ?: ""
                    val result = Response(
                        it.code,
                        it.message,
                        headers,
                        body,
                        body.toByteArray(),
                        it.request.url.toString()
                    )
                    try {
                        callback.onSuccess(result)
                    } catch (e: Exception) {
                        callback.onError(e)
                    } finally {
                        cancellable.setFinished()
                    }
                }
            }
        })
        return cancellable
    }
}
