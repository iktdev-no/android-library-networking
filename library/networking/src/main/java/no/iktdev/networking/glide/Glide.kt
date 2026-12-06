package no.iktdev.networking.glide

import android.content.Context
import android.graphics.drawable.Drawable
import android.net.Uri
import android.widget.ImageView
import com.bumptech.glide.RequestBuilder
import com.bumptech.glide.load.model.GlideUrl
import com.bumptech.glide.load.model.LazyHeaders
import com.bumptech.glide.Glide as AndroidGlide
import java.net.URL
import androidx.core.net.toUri

/**
 * Small Glide facade for server images. Configure a base URL, bearer token and
 * TLS policy, then use [load] or [clear]. These methods do not expose Glide's
 * RequestManager or OkHttp types to the consuming application.
 */
class Glide private constructor() {

    companion object {
        private val global = Glide()
        private val LOCAL_URI_SCHEMES = setOf("file", "content", "android.resource")

        /** Configure the process-wide instance with a server base URL. */
        fun usingUrl(url: String): Glide = global.usingBaseUrl(url)

        fun withBearerToken(token: String): Glide = global.withToken(token)

        /** Explicitly permits sending bearer credentials over unencrypted HTTP. */
        fun allowInsecureHttpBearerToken(allow: Boolean = true): Glide =
            global.allowHttpBearerToken(allow)

        fun withoutBearerToken(): Glide = global.withoutToken()

        fun withDefaultTrust(): Glide = global.withTrust(GlideTlsMode.DefaultTrust)

        fun withPinnedPublicKey(sha256Key: String): Glide = global.withPin(sha256Key)

        /** Accept any certificate and hostname. Use only for explicitly trusted servers. */
        fun withAnyTrust(): Glide = global.withTrust(GlideTlsMode.AnyTrust)

        /** Resolve settings at request time, for example from the active server state. */
        fun usingConfigProvider(provider: () -> GlideServerConfig): Glide =
            global.usingConfigProvider(provider)

        /** Load using the process-wide configuration. */
        fun load(imageView: ImageView, pathOrUrl: String) =
            global.loadInto(imageView, pathOrUrl)

        /** Load using the process-wide configuration. */
        @Deprecated("Use Glide.load(imageView, path); this exposes Glide's RequestBuilder type")
        fun load(context: Context, pathOrUrl: String): RequestBuilder<Drawable> =
            global.loadWith(context, pathOrUrl)

        @Deprecated("Use Glide.load(...); GlideUrl does not carry this wrapper's TLS policy")
        fun getUrl(pathOrUrl: String): GlideUrl = global.getUrl(pathOrUrl)

        /** Clear an image request without exposing Glide's RequestManager type. */
        fun clear(imageView: ImageView) = global.clearRequest(imageView)

        /** Create an independent client with its own configuration. */
        fun create(): Glide = Glide()

        /**
         * Legacy escape hatch. Prefer [load] and [clear], which keep Glide's
         * implementation types out of the consumer's compile classpath.
         */
        @Deprecated("Use Glide.load(...) and Glide.clear(...) instead")
        fun with(context: Context) = AndroidGlide.with(context)

        /** Legacy escape hatch retained for source compatibility. */
        @Deprecated("Use Glide.load(...) and Glide.clear(...) instead")
        fun with(imageView: ImageView) = AndroidGlide.with(imageView)
    }

    @Volatile
    private var config = GlideConfig()

    @Volatile
    private var configProvider: (() -> GlideServerConfig)? = null

    fun usingConfigProvider(provider: () -> GlideServerConfig): Glide = apply {
        configProvider = provider
    }

    fun clearConfigProvider(): Glide = apply {
        configProvider = null
    }

    fun usingBaseUrl(url: String): Glide = apply {
        validateBaseUrl(url)
        config = config.copy(baseUrl = url)
    }

    fun withToken(token: String): Glide = apply {
        config = config.copy(bearerToken = token)
    }

    fun withoutToken(): Glide = apply {
        config = config.copy(bearerToken = null)
    }

    fun allowHttpBearerToken(allow: Boolean = true): Glide = apply {
        config = config.copy(allowBearerTokenOverHttp = allow)
    }

    fun withTrust(mode: GlideTlsMode): Glide = apply {
        require(mode != GlideTlsMode.PinnedPublicKey) {
            "Use withPin() to configure pinned TLS"
        }
        config = config.copy(tlsMode = mode, pinnedPublicKeySha256 = null)
    }

    fun withPin(sha256Key: String): Glide = apply {
        require(sha256Key.isNotBlank()) { "Pinned public key SHA-256 cannot be blank" }
        config = config.copy(
            tlsMode = GlideTlsMode.PinnedPublicKey,
            pinnedPublicKeySha256 = sha256Key,
        )
    }

    fun load(imageView: ImageView, pathOrUrl: String) {
        loadInto(imageView, pathOrUrl)
    }

    @Deprecated("Use Glide.load(imageView, path); this exposes Glide's RequestBuilder type")
    fun load(context: Context, pathOrUrl: String): RequestBuilder<Drawable> =
        loadWith(context, pathOrUrl)

    fun clear(imageView: ImageView) = clearRequest(imageView)

    private fun loadInto(imageView: ImageView, pathOrUrl: String) {
        val uri = pathOrUrl.toUri()
        if (uri.scheme in LOCAL_URI_SCHEMES) {
            AndroidGlide.with(imageView).load(uri).into(imageView)
        } else {
            loadWith(imageView.context, pathOrUrl).into(imageView)
        }
    }

    private fun clearRequest(imageView: ImageView) {
        AndroidGlide.with(imageView).clear(imageView)
    }

    private fun loadWith(context: Context, pathOrUrl: String): RequestBuilder<Drawable> {
        val engine = AndroidGlide.get(context)
        GlideRequestModelLoader.register(engine)
        return AndroidGlide.with(context).load(createModel(pathOrUrl))
    }

    private fun createModel(pathOrUrl: String): GlideRequestModel {
        val current = currentConfig()
        val url = resolveUrl(current.baseUrl, pathOrUrl)
        val isHttps = url.startsWith("https://", ignoreCase = true)
        val token = current.bearerToken
            ?.takeIf(String::isNotBlank)
            ?.takeIf { isHttps || current.allowBearerTokenOverHttp }
        return GlideRequestModel(
            url = url,
            bearerToken = token,
            tlsMode = current.tlsMode,
            pinnedPublicKeySha256 = current.pinnedPublicKeySha256,
        )
    }

    private fun currentConfig(): GlideConfig {
        val dynamic = configProvider?.invoke() ?: return config
        return GlideConfig(
            baseUrl = dynamic.baseUrl,
            bearerToken = dynamic.bearerToken,
            tlsMode = dynamic.tlsMode,
            pinnedPublicKeySha256 = dynamic.pinnedPublicKeySha256,
            allowBearerTokenOverHttp = dynamic.allowBearerTokenOverHttp,
        )
    }

    /** Legacy method retained for callers that explicitly build GlideUrl requests. */
    @Deprecated("Use Glide.load(...); GlideUrl does not carry this wrapper's TLS policy")
    fun getUrl(pathOrUrl: String): GlideUrl {
        val current = currentConfig()
        val url = resolveUrl(current.baseUrl, pathOrUrl)
        val canSendToken = url.startsWith("https://", ignoreCase = true) ||
            current.allowBearerTokenOverHttp
        val headers = LazyHeaders.Builder().apply {
            current.bearerToken?.takeIf(String::isNotBlank)?.takeIf { canSendToken }?.let {
                addHeader("Authorization", "Bearer $it")
            }
        }.build()
        return GlideUrl(url, headers)
    }

    private fun resolveUrl(baseUrl: String?, pathOrUrl: String): String {
        val parsed = runCatching { URL(pathOrUrl) }.getOrNull()
        if (parsed != null) {
            require(parsed.protocol.equals("http", true) || parsed.protocol.equals("https", true)) {
                "Image URL must use HTTP or HTTPS"
            }
            require(parsed.host.isNotBlank()) { "Image URL must include a host" }
            return parsed.toString()
        }

        val base = requireNotNull(baseUrl) {
            "No base URL configured. Configure usingUrl(...) or provide an absolute HTTP(S) URL."
        }
        return URL(URL(if (base.endsWith('/')) base else "$base/"), pathOrUrl).toString()
    }

    private fun validateBaseUrl(url: String) {
        val parsed = URL(url)
        require(
            (parsed.protocol.equals("http", true) || parsed.protocol.equals("https", true)) &&
                parsed.host.isNotBlank(),
        ) { "Base URL must be an absolute HTTP or HTTPS URL" }
    }
}

data class GlideServerConfig(
    val baseUrl: String,
    val bearerToken: String?,
    val tlsMode: GlideTlsMode = GlideTlsMode.DefaultTrust,
    val pinnedPublicKeySha256: String? = null,
    val allowBearerTokenOverHttp: Boolean = false,
)

private data class GlideConfig(
    val baseUrl: String? = null,
    val bearerToken: String? = null,
    val tlsMode: GlideTlsMode = GlideTlsMode.DefaultTrust,
    val pinnedPublicKeySha256: String? = null,
    val allowBearerTokenOverHttp: Boolean = false,
)

enum class GlideTlsMode {
    DefaultTrust,
    PinnedPublicKey,
    AnyTrust,
}
