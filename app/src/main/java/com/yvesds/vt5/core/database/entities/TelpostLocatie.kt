package com.yvesds.vt5.core.database.entities

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class TelpostLocatie(
    val telpostid: String,
    val latitude: Double,
    val longitude: Double,
    val timestamp: Long = System.currentTimeMillis(),
    val telpostnaam: String? = null,
    @SerialName("is_pelagic")
    val isPelagic: Boolean? = null,
    val biotoop: String? = null,
    @SerialName("trekrichting_voorjaar")
    val trekrichtingVoorjaar: String? = null,
    @SerialName("trekrichting_najaar")
    val trekrichtingNajaar: String? = null
)

@Serializable
data class TelpostLocatiesRoot(
    val locaties: List<TelpostLocatie> = emptyList()
)
