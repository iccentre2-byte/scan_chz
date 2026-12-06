package com.tsd.czsetcollector

internal data class FirstBoxProfile(val gtin: String, val candidates: List<OrganizationProfile>) {
    companion object {
        fun find(codes: List<String?>, current: OrganizationProfile, profiles: List<OrganizationProfile>,
                 camera: Boolean): FirstBoxProfile? {
            val gtins = codes.mapNotNull { raw ->
                raw?.let { runCatching { Codes.normalize(it).substring(2, 16) }.getOrNull() }
            }.toSet()
            if (current.template.setGtin in gtins) return null
            val candidates = profiles.filter { profile ->
                profile != current && profile.template.setGtin in gtins &&
                    profile.template.setGtin !in current.template.expected &&
                    (!camera || profile.template.setGtin !in profile.template.expected) &&
                    runCatching { WorkSession().enter(profile, null) }.isSuccess
            }.distinct()
            val gtin = candidates.map { it.template.setGtin }.distinct().singleOrNull() ?: return null
            return FirstBoxProfile(gtin, candidates)
        }
    }
}
