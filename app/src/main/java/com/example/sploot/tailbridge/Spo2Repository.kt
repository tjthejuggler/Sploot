package com.example.sploot.tailbridge

import com.example.sploot.data.db.Spo2NightDao
import com.example.sploot.data.db.Spo2NightEntity

/** Thin repository over [Spo2NightDao] returning domain [Spo2Night]s. */
class Spo2Repository(private val dao: Spo2NightDao) {

    suspend fun byDate(date: String): Spo2Night? =
        dao.byDate(date)?.let(Spo2NightParser::fromEntity)

    suspend fun dates(): Set<String> = dao.dates().toSet()

    suspend fun upsert(night: Spo2Night, fetchedAtEpochMs: Long) =
        dao.upsert(Spo2NightParser.toEntity(night, fetchedAtEpochMs))

    suspend fun rawByDate(date: String): Spo2NightEntity? = dao.byDate(date)

    suspend fun delete(date: String) = dao.delete(date)
}
