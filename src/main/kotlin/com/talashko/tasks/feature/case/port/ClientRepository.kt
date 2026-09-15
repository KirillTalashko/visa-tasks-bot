package com.talashko.tasks.feature.case.port

import com.talashko.tasks.feature.case.model.Client
import com.talashko.tasks.feature.case.model.ClientDraft
import com.talashko.tasks.feature.case.model.ClientId

/**
 * Persistence for the client (person) entity. Same conventions as
 * [CaseRepository]: `suspend` marks the blocking JDBC call, bookkeeping
 * timestamps are stamped by the implementation.
 */
interface ClientRepository {

    /** Creates the client and assigns its "CL-NNNN" code. */
    suspend fun create(draft: ClientDraft): Client

    suspend fun findById(id: ClientId): Client?

    /** Looks up by the human-readable code, e.g. "CL-0001". */
    suspend fun findByCode(code: String): Client?

    /**
     * Case-insensitive substring match on the full name, Cyrillic included.
     * `%` and `_` are matched literally.
     */
    suspend fun search(query: String): List<Client>

    /** Every client, oldest first. */
    suspend fun listAll(): List<Client>

    /**
     * Sets [lastContactDate] - written from the /client intake, and again
     * automatically when one of this client's cases is closed. Returns false only
     * if no such client exists.
     */
    suspend fun setLastContactDate(id: ClientId, date: String): Boolean
}
