package com.openandroidintelligence.gateway.schema

import java.math.BigDecimal
import java.time.OffsetDateTime
import java.util.Collections
import java.util.IdentityHashMap

/** 相同规则可以递归进入不同输入节点。重复访问同一规则和输入时拒绝。 */
object CapabilitySchemaValidator {
    fun accepts(schema: JsonValue, value: JsonValue): Boolean = try {
        Validation().check(schema, value, schema)
    } catch (failure: IllegalArgumentException) {
        reject(failure)
    } catch (failure: java.time.DateTimeException) {
        reject(failure)
    } catch (failure: ArithmeticException) {
        reject(failure)
    }

    private fun reject(failure: Exception): Boolean {
        java.util.logging.Logger.getLogger("CapabilitySchema").fine(failure.javaClass.simpleName)
        return false
    }

    private class Validation {
        private val active = IdentityHashMap<JsonValue,MutableSet<JsonValue>>()
        fun check(schema: JsonValue, value: JsonValue, root: JsonValue): Boolean {
            val values = active.getOrPut(schema) { Collections.newSetFromMap(IdentityHashMap<JsonValue,Boolean>()) }
            if (!values.add(value)) return false
            try { return valid(schema,value,root,this) }
            finally { values.remove(value); if (values.isEmpty()) active.remove(schema) }
        }
    }

    private val supported = setOf("type","properties","required","additionalProperties","enum","const","minLength","maxLength","pattern","format",
        "minimum","maximum","exclusiveMinimum","exclusiveMaximum","multipleOf","minItems","maxItems","uniqueItems","items","allOf","anyOf","oneOf",
        "\$defs","\$ref","title","description","\$schema","\$id")

    private fun valid(schema: JsonValue, value: JsonValue, root: JsonValue, validation: Validation): Boolean {
        val s = schema as? JsonValue.JObject ?: return (schema as? JsonValue.JBool)?.value == true
        if (s.fields.any { it.first !in supported } || s.fields.map { it.first }.distinct().size != s.fields.size) return false
        return Rule(s, root, validation).matches(value)
    }

    private class Rule(
        private val s: JsonValue.JObject, private val root: JsonValue, private val validation: Validation,
    ) {
        private fun field(key: String) = s.fields.firstOrNull { it.first == key }?.second
        private fun number(key: String) = (field(key) as? JsonValue.JNumber)?.raw?.toBigDecimal()

        fun matches(value: JsonValue): Boolean {
            if (!referenceMatches(value) || !allowed(value) || !typeMatches(value)) return false
            return constraintsMatch(value) && groupsMatch(value)
        }

        private fun referenceMatches(value: JsonValue): Boolean {
            field("\$ref")?.let { reference ->
                val ref = (reference as? JsonValue.JString)?.value ?: return false
                if (!ref.startsWith("#/\$defs/") || ref.length <= "#/\$defs/".length) return false
                var target = root
                for (token in ref.removePrefix("#/").split('/')) {
                    if (Regex("~(?![01])").containsMatchIn(token)) return false
                    target = JsonFields.field(target as? JsonValue.JObject,token.replace("~1","/").replace("~0","~")) ?: return false
                }
                if (!validation.check(target,value,root)) return false
            }
            return true
        }

        private fun allowed(value: JsonValue): Boolean {
            field("const")?.let { if (Json.canonical(it) != Json.canonical(value)) return false }
            (field("enum") as? JsonValue.JArray)?.let { if (it.items.none { candidate -> Json.canonical(candidate) == Json.canonical(value) }) return false }
            return true
        }

        private fun typeMatches(value: JsonValue): Boolean = when ((field("type") as? JsonValue.JString)?.value) {
            null -> true
            "object" -> value is JsonValue.JObject; "array" -> value is JsonValue.JArray; "string" -> value is JsonValue.JString
            "boolean" -> value is JsonValue.JBool; "null" -> value is JsonValue.JNull
            "number" -> value is JsonValue.JNumber
            "integer" -> isInteger(value)
            else -> false
        }

        private fun isInteger(value: JsonValue) =
            value is JsonValue.JNumber && value.raw.toBigDecimal().stripTrailingZeros().scale() <= 0

        private fun constraintsMatch(value: JsonValue) = when (value) {
            is JsonValue.JObject -> validObject(value)
            is JsonValue.JString -> validString(value)
            is JsonValue.JNumber -> validNumber(value)
            is JsonValue.JArray -> validArray(value)
            else -> true
        }

        private fun validObject(value: JsonValue.JObject): Boolean {
            val keys = value.fields.map { it.first }.toSet()
            if (keys.size != value.fields.size) return false
            val props = (field("properties") as? JsonValue.JObject)?.fields?.toMap().orEmpty()
            if (field("additionalProperties") == JsonValue.JBool(false) && value.fields.any { it.first !in props }) return false
            val required = (field("required") as? JsonValue.JArray)?.items.orEmpty()
            if (required.any { (it as? JsonValue.JString)?.value !in keys }) return false
            return value.fields.all { (key, item) -> props[key]?.let { validation.check(it, item, root) } != false }
        }

        private fun inRange(value: BigDecimal, min: String, max: String) =
            number(min)?.let { value < it } != true && number(max)?.let { value > it } != true

        private fun validString(value: JsonValue.JString): Boolean {
            val length = value.value.codePointCount(0,value.value.length).toBigDecimal()
            if (!inRange(length, "minLength", "maxLength")) return false
            (field("pattern") as? JsonValue.JString)?.let { if (!Regex(it.value).containsMatchIn(value.value)) return false }
            when ((field("format") as? JsonValue.JString)?.value) {
                null -> return true
                "date-time" -> OffsetDateTime.parse(value.value)
                "uuid" -> java.util.UUID.fromString(value.value)
                else -> return false
            }
            return true
        }

        private fun validNumber(value: JsonValue.JNumber): Boolean {
            val n = value.raw.toBigDecimal()
            if (!inRange(n, "minimum", "maximum")) return false
            if (number("exclusiveMinimum")?.let { n <= it } == true) return false
            if (number("exclusiveMaximum")?.let { n >= it } == true) return false
            val multiple = number("multipleOf") ?: return true
            return multiple > BigDecimal.ZERO && n.remainder(multiple).compareTo(BigDecimal.ZERO) == 0
        }

        private fun validArray(value: JsonValue.JArray): Boolean {
            if (!inRange(value.items.size.toBigDecimal(), "minItems", "maxItems")) return false
            if (field("uniqueItems") == JsonValue.JBool(true) && value.items.map(Json::canonical).distinct().size != value.items.size) return false
            field("items")?.let { child -> if (value.items.any { !validation.check(child,it,root) }) return false }
            return true
        }

        private fun groupsMatch(value: JsonValue): Boolean {
            for (key in listOf("allOf","anyOf","oneOf")) {
                val group = field(key) as? JsonValue.JArray ?: continue
                val matches = group.items.count { validation.check(it,value,root) }
                if (key == "allOf" && matches != group.items.size || key == "anyOf" && matches == 0 || key == "oneOf" && matches != 1) return false
            }
            return true
        }
    }
}
