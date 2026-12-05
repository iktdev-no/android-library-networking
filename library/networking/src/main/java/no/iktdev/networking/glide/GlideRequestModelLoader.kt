package no.iktdev.networking.glide

import com.bumptech.glide.Glide as AndroidGlide
import com.bumptech.glide.load.DataSource
import com.bumptech.glide.load.Key
import com.bumptech.glide.load.Options
import com.bumptech.glide.load.data.DataFetcher
import com.bumptech.glide.load.model.ModelLoader
import com.bumptech.glide.load.model.ModelLoaderFactory
import com.bumptech.glide.load.model.MultiModelLoaderFactory
import com.bumptech.glide.signature.ObjectKey
import no.iktdev.networking.security.TlsConfig
import okhttp3.Call
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.Collections
import java.util.WeakHashMap

/** A private Glide model so TLS changes do not replace the application's GlideUrl loader. */
internal data class GlideRequestModel(
    val url: String,
    val bearerToken: String?,
    val tlsMode: GlideTlsMode,
    val pinnedPublicKeySha256: String?,
) {
    val cacheKey: Key by lazy {
        val tokenDigest = bearerToken?.let {
            MessageDigest.getInstance("SHA-256")
                .digest(it.toByteArray(Charsets.UTF_8))
                .joinToString("") { byte -> "%02x".format(byte) }
        }.orEmpty()
        ObjectKey("$url|${tlsMode.name}|${pinnedPublicKeySha256.orEmpty()}|$tokenDigest")
    }
}

internal class GlideRequestModelLoader : ModelLoader<GlideRequestModel, InputStream> {
    override fun handles(model: GlideRequestModel): Boolean = true

    override fun buildLoadData(
        model: GlideRequestModel,
        width: Int,
        height: Int,
        options: Options,
    ): ModelLoader.LoadData<InputStream> =
        ModelLoader.LoadData(model.cacheKey, GlideRequestFetcher(model))

    internal class Factory : ModelLoaderFactory<GlideRequestModel, InputStream> {
        override fun build(multiFactory: MultiModelLoaderFactory): ModelLoader<GlideRequestModel, InputStream> =
            GlideRequestModelLoader()

        override fun teardown() = Unit
    }

    companion object {
        private val lock = Any()
        private val registeredEngines =
            Collections.newSetFromMap(WeakHashMap<AndroidGlide, Boolean>())

        fun register(engine: AndroidGlide) {
            synchronized(lock) {
                if (!registeredEngines.add(engine)) return
                engine.registry.append(
                    GlideRequestModel::class.java,
                    InputStream::class.java,
                    Factory(),
                )
            }
        }
    }
}

private class GlideRequestFetcher(
    private val model: GlideRequestModel,
) : DataFetcher<InputStream> {
    private val lock = Any()

    @Volatile
    private var cancelled = false

    @Volatile
    private var call: Call? = null

    @Volatile
    private var response: Response? = null

    override fun loadData(
        priority: com.bumptech.glide.Priority,
        callback: DataFetcher.DataCallback<in InputStream>,
    ) {
        try {
            val request = Request.Builder()
                .url(model.url)
                .headers(Headers.Builder().apply {
                    model.bearerToken?.let { add("Authorization", "Bearer $it") }
                }.build())
                .get()
                .build()
            val requestCall = GlideHttpClients.client(model).newCall(request)
            synchronized(lock) {
                if (cancelled) {
                    requestCall.cancel()
                    return
                }
                call = requestCall
            }
            requestCall.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: Call, error: IOException) {
                    if (!cancelled) callback.onLoadFailed(error)
                }

                override fun onResponse(call: Call, response: Response) {
                    if (cancelled) {
                        response.close()
                        return
                    }
                    if (!response.isSuccessful) {
                        response.close()
                        if (!cancelled) {
                            callback.onLoadFailed(IOException("Image request failed with HTTP ${response.code}"))
                        }
                        return
                    }
                    val body = response.body
                    if (body == null) {
                        response.close()
                        if (!cancelled) callback.onLoadFailed(IOException("Image response had no body"))
                        return
                    }
                    synchronized(lock) {
                        if (cancelled) {
                            response.close()
                            return
                        }
                        this@GlideRequestFetcher.response = response
                    }
                    callback.onDataReady(body.byteStream())
                }
            })
        } catch (error: Exception) {
            callback.onLoadFailed(if (error is IOException) error else IOException("Could not load image", error))
        }
    }

    override fun cleanup() {
        synchronized(lock) {
            cancelled = true
            response?.close()
            response = null
            call = null
        }
    }

    override fun cancel() {
        synchronized(lock) {
            cancelled = true
            call?.cancel()
        }
    }

    override fun getDataClass(): Class<InputStream> = InputStream::class.java

    override fun getDataSource(): DataSource = DataSource.REMOTE
}

private object GlideHttpClients {
    private val defaultClient = OkHttpClient()
    private val clients = mutableMapOf<Pair<GlideTlsMode, String?>, OkHttpClient>()

    @Synchronized
    fun client(model: GlideRequestModel): OkHttpClient = when (model.tlsMode) {
        GlideTlsMode.DefaultTrust -> defaultClient
        GlideTlsMode.AnyTrust -> cached(model.tlsMode, null) { TlsConfig.insecure() }
        GlideTlsMode.PinnedPublicKey -> cached(model.tlsMode, model.pinnedPublicKeySha256) {
            TlsConfig.pinned(requireNotNull(model.pinnedPublicKeySha256) {
                "Pinned-public-key mode requires a SHA-256 pin"
            })
        }
    }

    private fun cached(
        mode: GlideTlsMode,
        pin: String?,
        tlsConfig: () -> TlsConfig,
    ): OkHttpClient = clients.getOrPut(mode to pin) {
        val tls = tlsConfig()
        OkHttpClient.Builder()
            .sslSocketFactory(tls.socketFactory, tls.trustManager)
            .hostnameVerifier(tls.hostnameVerifier ?: javax.net.ssl.HttpsURLConnection.getDefaultHostnameVerifier())
            .build()
    }
}
