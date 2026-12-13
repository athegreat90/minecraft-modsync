package de.alexandermora.modsync.server.system

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.hibernate.annotations.Immutable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.stereotype.Repository

/** Name of the setting that identifies this control plane to clients; written once at startup. */
const val CONTROL_PLANE_ID = "control_plane_id"

/**
 * One row of `system_settings`, read-only: the startup runner writes it with plain JDBC.
 *
 * @property name Setting name.
 * @property value Setting value.
 */
@Entity
@Immutable
@Table(name = "system_settings")
class SystemSetting(
    @Id @Column(length = 80) var name: String = "",
    @Column(nullable = false, columnDefinition = "TEXT") var value: String = ""
)

/** Repository of [SystemSetting] rows. */
@Repository
interface SystemSettingRepository : JpaRepository<SystemSetting, String>
