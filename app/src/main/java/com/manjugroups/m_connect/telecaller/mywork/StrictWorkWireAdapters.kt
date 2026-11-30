package com.manjugroups.m_connect.telecaller.mywork

import androidx.annotation.Keep
import com.google.gson.JsonParseException
import com.google.gson.TypeAdapter
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.google.gson.stream.JsonWriter

/** These new permission-bearing wire fields must not use Gson's scalar coercion. */
@Keep
class StrictWorkStringAdapter : TypeAdapter<String>() {
    override fun read(input: JsonReader): String {
        if (input.peek() != JsonToken.STRING) throw JsonParseException("Expected a string identity")
        return input.nextString()
    }
    override fun write(output: JsonWriter, value: String?) { output.value(value) }
}
@Keep
class StrictWorkBooleanAdapter : TypeAdapter<Boolean>() {
    override fun read(input: JsonReader): Boolean {
        if (input.peek() != JsonToken.BOOLEAN) throw JsonParseException("Expected a boolean permission")
        return input.nextBoolean()
    }
    override fun write(output: JsonWriter, value: Boolean?) { output.value(value) }
}
