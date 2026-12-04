package no.iktdev.networking.rest

import com.google.gson.Gson
import java.lang.reflect.Type

/** JSON serialization strategy used by [DefaultClient]. */
interface JsonCodec {
    fun serialize(value: Any?): String

    fun <T> deserialize(json: String, type: Type): T?
}

/** Default codec kept for compatibility with existing networking-library consumers. */
object GsonJsonCodec : JsonCodec {
    private val gson = Gson()

    override fun serialize(value: Any?): String = gson.toJson(value)

    override fun <T> deserialize(json: String, type: Type): T? = gson.fromJson(json, type)
}
