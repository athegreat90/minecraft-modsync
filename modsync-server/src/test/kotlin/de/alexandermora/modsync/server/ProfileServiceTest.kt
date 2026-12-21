package de.alexandermora.modsync.server

import de.alexandermora.modsync.domain.Artifact
import de.alexandermora.modsync.domain.Classification
import de.alexandermora.modsync.domain.PersonalProfile
import de.alexandermora.modsync.modrinth.Modrinth
import de.alexandermora.modsync.modrinth.ModrinthUnavailable
import de.alexandermora.modsync.server.common.AuditService
import de.alexandermora.modsync.server.common.Conflict
import de.alexandermora.modsync.server.common.ServiceUnavailable
import de.alexandermora.modsync.server.profile.ChildKeyTaken
import de.alexandermora.modsync.server.profile.PersonalProfileEntity
import de.alexandermora.modsync.server.profile.PersonalProfileModRepository
import de.alexandermora.modsync.server.profile.PersonalProfileRepository
import de.alexandermora.modsync.server.profile.ProfileService
import de.alexandermora.modsync.server.usercreated.UserCreatedRepository
import jakarta.persistence.EntityManager
import jakarta.persistence.PersistenceException
import jakarta.persistence.Query
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.mockito.Mockito
import org.springframework.dao.CannotAcquireLockException
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.HttpStatus
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionSystemException
import org.springframework.transaction.support.SimpleTransactionStatus
import org.springframework.web.server.ResponseStatusException
import java.sql.SQLIntegrityConstraintViolationException
import java.sql.SQLTransactionRollbackException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Verifies personal profile ownership and validation without a database. */
class ProfileServiceTest {
    private val id = "11111111-1111-1111-1111-111111111111"
    private val profiles = Mockito.mock(PersonalProfileRepository::class.java)
    private val modrinth = Mockito.mock(Modrinth::class.java)
    private val userCreated = Mockito.mock(UserCreatedRepository::class.java)
    private val service =
        ProfileService(
            profiles,
            Mockito.mock(PersonalProfileModRepository::class.java),
            modrinth,
            Mockito.mock(AuditService::class.java),
            userCreated,
            Mockito.mock(EntityManager::class.java),
            Mockito.mock(PlatformTransactionManager::class.java).also {
                Mockito.`when`(it.getTransaction(Mockito.any())).thenReturn(SimpleTransactionStatus())
            }
        )

    /** The id in the body must equal the path id. */
    @Test
    fun saveRejectsIdMismatch() {
        assertFailsWith<IllegalArgumentException> { service.save("user", id, PersonalProfile("22222222-2222-2222-2222-222222222222", "p", emptyList())) }
    }

    /** Names must be 1-200 characters. */
    @Test
    fun saveRejectsEmptyName() {
        assertFailsWith<IllegalArgumentException> { service.save("user", id, PersonalProfile(id, "", emptyList())) }
    }

    /** A profile owned by another user is a conflict, not an overwrite. */
    @Test
    fun saveRejectsForeignProfile() {
        // Without artifacts there is no check before the write: the owner is checked under the row lock.
        Mockito.`when`(profiles.existsById(id)).thenReturn(true)
        Mockito.`when`(profiles.lockById(id)).thenReturn(PersonalProfileEntity(id = id, userId = "someone-else"))
        val error = assertFailsWith<ResponseStatusException> { service.save("user", id, PersonalProfile(id, "p", emptyList())) }
        assertEquals(HttpStatus.CONFLICT, error.statusCode)
    }

    /** A known foreign owner is refused before any artifact is looked up on Modrinth. */
    @Test
    fun foreignProfileNeverReachesModrinth() {
        Mockito.`when`(profiles.findOwnerById(id)).thenReturn("someone-else")

        val error = assertFailsWith<ResponseStatusException> { service.save("user", id, profileWith("p")) }

        assertEquals(HttpStatus.CONFLICT, error.statusCode)
        Mockito.verifyNoInteractions(modrinth)
    }

    /** A valid identification response may omit an unknown artifact. */
    @Test
    fun unknownArtifactIsAConflict() {
        val request = profileOf("a")
        Mockito.doReturn(emptyMap<String, Artifact>()).`when`(modrinth).artifacts(Mockito.anyList())
        assertEquals(HttpStatus.CONFLICT, assertFailsWith<ResponseStatusException> { service.save("user", id, request) }.statusCode)
    }

    /** A Modrinth outage is a typed 503, not a 500 or a refusal. */
    @Test
    fun modrinthOutageIsUnavailable() {
        Mockito.`when`(modrinth.project("p")).thenThrow(ModrinthUnavailable("Modrinth temporarily unavailable"))

        val error = assertFailsWith<ServiceUnavailable> { service.save("user", id, profileWith("p")) }

        assertEquals("PROVIDER_UNAVAILABLE", error.code)
        assertEquals("Modrinth is temporarily unavailable", error.message)
    }

    /** CurseForge cannot prove a mod is client-only, so it is refused without asking anyone. */
    @Test
    fun saveRejectsCurseForgeProjects() {
        val error = assertFailsWith<ResponseStatusException> { service.save("user", id, profileWith("curseforge:7")) }

        assertEquals("Personal profiles support only Modrinth projects", error.reason)
        Mockito.verifyNoInteractions(modrinth)
    }

    /** A user-created file never leaves the server through a profile. */
    @Test
    fun saveRejectsUserCreatedFiles() {
        Mockito.`when`(userCreated.existsByEnabledTrueAndLastSeenSha512In(listOf("a".repeat(128)))).thenReturn(true)

        val error = assertFailsWith<ResponseStatusException> { service.save("user", id, profileWith("p")) }

        assertEquals("User-created mods cannot be added to a personal profile", error.reason)
        Mockito.verifyNoInteractions(modrinth)
    }

    /** A profile asking for one artifact of [project]. */
    private fun profileWith(project: String) =
        PersonalProfile(id, "p", listOf(Artifact(project, "v1", "p.jar", "a".repeat(128), 1, null, setOf("1.21.1"), setOf("neoforge"), Classification.CLIENT_ONLY)))

    /** Listing an empty account yields no profiles. */
    @Test
    fun listIsEmptyForNewUsers() {
        assertEquals(emptyList(), service.list("user"))
    }

    /**
     * A write attempt whose rollback fails is not replayed, even though the attempt itself failed with a deadlock: the
     * rollback failure is thrown once, not answered "busy", and nothing is audited.
     */
    @Test
    fun aFailedRollbackEndsTheSaveAfterOneAttempt() {
        val audit = Mockito.mock(AuditService::class.java)
        val manager = Mockito.mock(PlatformTransactionManager::class.java)
        Mockito.`when`(manager.getTransaction(Mockito.any())).thenReturn(SimpleTransactionStatus())
        Mockito.doThrow(TransactionSystemException("Could not roll back JPA transaction")).`when`(manager).rollback(Mockito.any())
        val deadlock = CannotAcquireLockException("could not execute statement", SQLTransactionRollbackException("Deadlock", "40001", 1213))
        Mockito.`when`(profiles.existsById(id)).thenThrow(deadlock)
        val rolledBack =
            ProfileService(profiles, Mockito.mock(PersonalProfileModRepository::class.java), modrinth, audit, userCreated, Mockito.mock(EntityManager::class.java), manager)

        val error = assertFailsWith<TransactionSystemException> { rolledBack.save("user", id, PersonalProfile(id, "p", emptyList())) }

        assertSame(deadlock, error.applicationException)
        Mockito.verify(profiles, Mockito.times(1)).existsById(id)
        Mockito.verify(manager, Mockito.times(1)).rollback(Mockito.any())
        Mockito.verifyNoInteractions(audit, modrinth)
    }

    /** An artifact insert's duplicate key with a single submitted project is no collision: never 409, never replayed, no confirmation query. */
    @Test
    fun aChildDuplicateKeyWithOneProjectIsNotACollision() {
        val entities = childInsertFails(childDuplicate())

        val error = assertFailsWith<ChildKeyTaken> { childService(entities).save("user", id, profileOf("only")) }

        assertTrue(error.cause is DataIntegrityViolationException)
        Mockito.verify(entities, Mockito.times(2)).flush()
        Mockito.verify(entities, Mockito.never()).createNativeQuery(Mockito.anyString())
    }

    /** A constraint violation other than a duplicate key at the artifact insert is thrown unchanged and not replayed. */
    @Test
    fun aMissingParentAtTheArtifactInsertIsNotACollision() {
        val missingParent = DataIntegrityViolationException("fk", SQLIntegrityConstraintViolationException("Cannot add a child row", "23000", 1452))
        val entities = childInsertFails(missingParent)

        val error = assertFailsWith<DataIntegrityViolationException> { childService(entities).save("user", id, profileOf("a", "b")) }

        assertSame(missingParent, error)
        Mockito.verify(entities, Mockito.times(2)).flush()
        Mockito.verify(entities, Mockito.never()).createNativeQuery(Mockito.anyString())
    }

    /**
     * Two submitted projects and a duplicate key become the collision 409 only when the database counts fewer
     * distinct ids under the column's collation; otherwise, or when the confirmation cannot run or reports an
     * unexpected collation name, the original failure is kept.
     */
    @Test
    fun aChildDuplicateKeyIsACollisionOnlyWhenTheDatabaseConfirmsIt() {
        val confirmed = childInsertFails(childDuplicate(), collation = "utf8mb4_uca1400_ai_ci", distinct = 1L)
        val conflict = assertFailsWith<Conflict> { childService(confirmed).save("user", id, profileOf("a", "b")) }
        assertEquals("PROFILE_PROJECT_ID_COLLISION", conflict.code)

        val apart = childInsertFails(childDuplicate(), collation = "utf8mb4_uca1400_ai_ci", distinct = 2L)
        assertFailsWith<ChildKeyTaken> { childService(apart).save("user", id, profileOf("a", "b")) }

        val odd = childInsertFails(childDuplicate(), collation = "utf8mb4_bin; drop table x", distinct = 1L)
        val unchecked = assertFailsWith<ChildKeyTaken> { childService(odd).save("user", id, profileOf("a", "b")) }
        assertTrue(unchecked.suppressed.single() is IllegalStateException)

        val unavailable = childInsertFails(childDuplicate())
        Mockito.`when`(unavailable.createNativeQuery(Mockito.anyString())).thenThrow(PersistenceException("query failed"))
        val kept = assertFailsWith<ChildKeyTaken> { childService(unavailable).save("user", id, profileOf("a", "b")) }
        assertTrue(kept.suppressed.single() is PersistenceException)
        Mockito.verify(unavailable, Mockito.times(2)).flush()
    }

    /** A rollback that fails after an artifact duplicate key leaves the outcome unknown: no confirmation, no 409, no replay. */
    @Test
    fun aFailedRollbackAfterAChildDuplicateKeyIsNotACollision() {
        val entities = childInsertFails(childDuplicate(), collation = "utf8mb4_uca1400_ai_ci", distinct = 1L)
        val manager = Mockito.mock(PlatformTransactionManager::class.java)
        Mockito.`when`(manager.getTransaction(Mockito.any())).thenReturn(SimpleTransactionStatus())
        Mockito.doThrow(TransactionSystemException("Could not roll back JPA transaction")).`when`(manager).rollback(Mockito.any())

        val error = assertFailsWith<TransactionSystemException> { childService(entities, manager).save("user", id, profileOf("a", "b")) }

        assertTrue(error.applicationException is ChildKeyTaken)
        Mockito.verify(entities, Mockito.times(2)).flush()
        Mockito.verify(entities, Mockito.never()).createNativeQuery(Mockito.anyString())
    }

    private fun childDuplicate() = DataIntegrityViolationException("dup", SQLIntegrityConstraintViolationException("Duplicate entry", "23000", 1062))

    /** A profile of client-only artifacts of [projects], each served by the mocked Modrinth. */
    private fun profileOf(vararg projects: String): PersonalProfile {
        val artifacts = projects.map { Artifact(it, "v1", "$it.jar", it.padEnd(128, '0'), 1, null, setOf("1.21.1"), setOf("neoforge"), Classification.CLIENT_ONLY) }
        Mockito.`when`(modrinth.project(Mockito.anyString())).thenReturn(JsonObject(mapOf("server_side" to JsonPrimitive("unsupported"))))
        Mockito.`when`(modrinth.artifacts(Mockito.anyList())).thenAnswer { call -> call.getArgument<List<String>>(0).associateWith { hash -> artifacts.first { it.sha512 == hash } } }
        return PersonalProfile(id, "p", artifacts)
    }

    /**
     * An entity manager whose profile insert succeeds and whose artifact insert fails with [failure]; the confirmation
     * queries report [collation] and then [distinct] when given.
     */
    private fun childInsertFails(
        failure: Throwable,
        collation: String? = null,
        distinct: Long? = null
    ): EntityManager {
        val entities = Mockito.mock(EntityManager::class.java)
        Mockito
            .doNothing()
            .doThrow(failure)
            .`when`(entities)
            .flush()
        if (collation != null) {
            val query = Mockito.mock(Query::class.java)
            Mockito.`when`(query.setParameter(Mockito.anyString(), Mockito.any())).thenReturn(query)
            Mockito.`when`(query.singleResult).thenReturn(collation, distinct)
            Mockito.`when`(entities.createNativeQuery(Mockito.anyString())).thenReturn(query)
        }
        return entities
    }

    private fun childService(
        entities: EntityManager,
        manager: PlatformTransactionManager =
            Mockito.mock(PlatformTransactionManager::class.java).also {
                Mockito.`when`(it.getTransaction(Mockito.any())).thenReturn(SimpleTransactionStatus())
            }
    ) = ProfileService(profiles, Mockito.mock(PersonalProfileModRepository::class.java), modrinth, Mockito.mock(AuditService::class.java), userCreated, entities, manager)
}
