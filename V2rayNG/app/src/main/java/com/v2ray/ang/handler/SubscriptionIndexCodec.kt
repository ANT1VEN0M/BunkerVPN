package com.v2ray.ang.handler

import com.v2ray.ang.util.JsonUtil

/**
 * Pure subscription-index parsing and filtering. Keeping this independent from MMKV
 * makes ordering and stale-ID behavior testable on a regular JVM.
 */
internal object SubscriptionIndexCodec {
    fun decode(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching { JsonUtil.fromJson(raw, Array<String>::class.java) }
            .getOrNull()
            ?.distinct()
            ?: emptyList()
    }

    fun filterExisting(ids: List<String>, existingIds: Set<String>): List<String> =
        ids.distinct().filter { it in existingIds }
}
