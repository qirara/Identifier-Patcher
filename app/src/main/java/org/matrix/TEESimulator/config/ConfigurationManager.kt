package org.matrix.TEESimulator.config

import android.content.pm.IPackageManager
import android.hardware.security.keymint.Tag
import android.os.Build
import android.os.FileObserver
import android.os.IBinder
import android.os.ServiceManager
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import org.matrix.TEESimulator.logging.SystemLogger

/**
 * Manages module configuration: which packages to process (`target.txt`) and the
 * `ATTESTATION_ID_*` overrides to apply (`attestation_ids.txt`). A FileObserver dynamically reloads
 * settings when the configuration files change.
 */
object ConfigurationManager {

    // --- Configuration Paths ---
    const val CONFIG_PATH = "/data/adb/identifier_patcher"
    private const val TARGET_PACKAGES_FILE = "target.txt"
    private const val ATTESTATION_IDS_FILE = "attestation_ids.txt"
    private val configRoot = File(CONFIG_PATH)

    // --- In-Memory Configuration State ---
    @Volatile private var packageRules = listOf<PackageRule>()
    @Volatile private var attestationIdOverrides = mapOf<Int, ByteArray>()

    // Cache for UID to package name resolution.
    private val uidToPackagesCache = ConcurrentHashMap<Int, Array<String>>()

    /**
     * Initializes the configuration manager by loading all settings from disk and starting the file
     * observer to watch for changes.
     */
    fun initialize() {
        configRoot.mkdirs()
        SystemLogger.info("Configuration root is: ${configRoot.absolutePath}")

        // Ensure the package manager service is running before we resolve any UIDs. This prevents a
        // race condition on startup.
        SystemLogger.info("Waiting for PackageManagerService to be ready...")
        if (getPackageManager() == null) {
            SystemLogger.error("PackageManagerService is not available. UID resolution may fail.")
        } else {
            SystemLogger.info("PackageManagerService is ready.")
        }

        // Initial load of all configuration files.
        loadTargetPackages(File(configRoot, TARGET_PACKAGES_FILE))
        loadAttestationIdOverrides(File(configRoot, ATTESTATION_IDS_FILE))

        // Start watching for any subsequent file changes.
        ConfigObserver.startWatching()
        SystemLogger.info("Configuration initialized and file observer started.")
    }

    /** Determines if no operation is needed for a given UID (i.e. it is not targeted). */
    fun shouldSkipUid(uid: Int): Boolean = !isUidTargeted(uid)

    /**
     * Returns true if the UID is covered by a target rule.
     *
     * The wildcard `*` rule matches every caller, including isolated processes (e.g. the GMS
     * DroidGuard process) that cannot be resolved to a package name, so it is checked first, before
     * any package resolution.
     */
    private fun isUidTargeted(uid: Int): Boolean {
        if (packageRules.any { it.type == RuleType.ALL }) return true

        val packages = getPackagesForUid(uid)
        if (packages.isEmpty()) return false
        return packages.any { pkg -> packageRules.any { rule -> rule.matches(pkg) } }
    }

    /** Returns the configured ATTESTATION_ID_* overrides. Empty values are ignored. */
    fun getAttestationIdOverrides(): Map<Int, ByteArray> = attestationIdOverrides

    /** Loads and parses `target.txt`, which defines package matching rules. */
    private fun loadTargetPackages(file: File) {
        if (!file.exists()) {
            SystemLogger.warning("Configuration file not found: ${file.absolutePath}")
            return
        }

        val newRules = mutableListOf<PackageRule>()

        try {
            file.readLines().forEach { line ->
                val trimmedLine = line.trim()
                if (trimmedLine.isEmpty() || trimmedLine.startsWith("#")) return@forEach

                if (trimmedLine.startsWith("[") && trimmedLine.endsWith("]")) return@forEach

                // Legacy per-rule mode suffixes ('!' = generate, '?' = patch) are obsolete now that
                // the only strategy is request rewriting. Strip them so that older configs keep
                // matching on the package name while the suffix is ignored.
                val pattern = trimmedLine.trimEnd('!', '?').trim()
                buildPackageRule(pattern)?.let { newRules += it }
            }

            // Atomically update the configuration state.
            packageRules = newRules
            uidToPackagesCache.clear() // Invalidate cache as package settings have changed.
            val summaryByType = newRules.groupingBy { it.type }.eachCount()
            SystemLogger.info(
                "Successfully loaded ${newRules.size} target rules. typeSummary=$summaryByType"
            )
        } catch (e: Exception) {
            SystemLogger.error("Failed to load or parse ${file.name}", e)
        }
    }

    /** Loads and parses `attestation_ids.txt`, which overrides ATTESTATION_ID_* fields. */
    private fun loadAttestationIdOverrides(file: File) {
        if (!file.exists()) {
            attestationIdOverrides = emptyMap()
            return
        }

        try {
            val newOverrides = mutableMapOf<Int, ByteArray>()

            file.readLines().forEach { line ->
                val trimmedLine = line.trim()
                if (trimmedLine.isEmpty() || trimmedLine.startsWith("#")) return@forEach

                val parts = trimmedLine.split('=', limit = 2)
                if (parts.size != 2) {
                    SystemLogger.warning(
                        "Ignore malformed attestation override line in ${file.name}: '$trimmedLine'"
                    )
                    return@forEach
                }

                val key = parts[0].trim().uppercase()
                val value = parts[1].trim()
                if (value.isEmpty()) return@forEach

                val tag = parseAttestationIdTag(key)
                if (tag == null) {
                    SystemLogger.warning(
                        "Ignore unknown attestation override key '$key' in ${file.name}."
                    )
                    return@forEach
                }

                newOverrides[tag] = value.toByteArray(StandardCharsets.UTF_8)
            }

            attestationIdOverrides = newOverrides
            SystemLogger.info(
                "Loaded ${newOverrides.size} ATTESTATION_ID_* override(s) from ${file.name}."
            )
        } catch (e: Exception) {
            SystemLogger.error("Failed to load or parse ${file.name}", e)
        }
    }

    private fun parseAttestationIdTag(name: String): Int? {
        return when (name) {
            "ATTESTATION_ID_BRAND" -> Tag.ATTESTATION_ID_BRAND
            "ATTESTATION_ID_DEVICE" -> Tag.ATTESTATION_ID_DEVICE
            "ATTESTATION_ID_PRODUCT" -> Tag.ATTESTATION_ID_PRODUCT
            "ATTESTATION_ID_SERIAL" -> Tag.ATTESTATION_ID_SERIAL
            "ATTESTATION_ID_IMEI" -> Tag.ATTESTATION_ID_IMEI
            "ATTESTATION_ID_MEID" -> Tag.ATTESTATION_ID_MEID
            "ATTESTATION_ID_MANUFACTURER" -> Tag.ATTESTATION_ID_MANUFACTURER
            "ATTESTATION_ID_MODEL" -> Tag.ATTESTATION_ID_MODEL
            "ATTESTATION_ID_SECOND_IMEI" -> Tag.ATTESTATION_ID_SECOND_IMEI
            else -> null
        }
    }

    private fun buildPackageRule(patternText: String): PackageRule? {
        val normalized = patternText.trim()
        if (normalized.isEmpty()) return null

        if (
            normalized.startsWith("regex:") || (normalized.startsWith("/") && normalized.endsWith("/"))
        ) {
            SystemLogger.warning(
                "Ignore target rule '$normalized': regex syntax is disabled, please use wildcard '*' instead."
            )
            return null
        }

        val type =
            when {
                normalized == "*" -> RuleType.ALL
                normalized.contains('*') -> RuleType.WILDCARD
                else -> RuleType.EXACT
            }

        return PackageRule(raw = normalized, type = type)
    }

    private fun wildcardMatches(pattern: String, text: String): Boolean {
        if (pattern == "*") return true
        if (!pattern.contains('*')) return pattern == text

        val parts = pattern.split('*')
        var index = 0

        if (!pattern.startsWith("*")) {
            val first = parts.firstOrNull() ?: ""
            if (!text.startsWith(first)) return false
            index = first.length
        }

        val start = if (pattern.startsWith("*")) 0 else 1
        val endExclusive = if (pattern.endsWith("*")) parts.size else parts.size - 1
        for (i in start until endExclusive) {
            val part = parts[i]
            if (part.isEmpty()) continue
            val found = text.indexOf(part, index)
            if (found < 0) return false
            index = found + part.length
        }

        if (!pattern.endsWith("*")) {
            val last = parts.lastOrNull() ?: ""
            if (last.isNotEmpty()) {
                return text.endsWith(last) && text.length >= index
            }
        }
        return true
    }

    /**
     * A FileObserver that monitors the configuration directory for changes and triggers reloads of
     * the relevant settings.
     */
    private object ConfigObserver : FileObserver(configRoot, CLOSE_WRITE or MOVED_TO or DELETE) {
        override fun onEvent(event: Int, path: String?) {
            path ?: return
            SystemLogger.info("Configuration file change detected: $path (event: $event)")

            val file = if (event != DELETE) File(configRoot, path) else null
            when (path) {
                TARGET_PACKAGES_FILE -> loadTargetPackages(file!!)
                ATTESTATION_IDS_FILE -> loadAttestationIdOverrides(file!!)
                else -> Unit
            }
        }
    }

    // --- System Service Utilities ---

    private var iPackageManager: IPackageManager? = null
    private val pmDeathRecipient =
        object : IBinder.DeathRecipient {
            override fun binderDied() {
                (iPackageManager as? IBinder)?.unlinkToDeath(this, 0)
                iPackageManager = null
                SystemLogger.warning("Package manager service died. Will try to reconnect.")
            }
        }

    /** Retrieves an instance of the IPackageManager service. */
    fun getPackageManager(): IPackageManager? {
        if (iPackageManager == null) {
            // Use a robust method to get the service binder.
            val binder = waitForSystemService("package") ?: return null
            binder.linkToDeath(pmDeathRecipient, 0)
            iPackageManager = IPackageManager.Stub.asInterface(binder)
        }
        return iPackageManager
    }

    /** Retrieves the package names associated with a UID. */
    fun getPackagesForUid(uid: Int): Array<String> {
        return uidToPackagesCache.getOrPut(uid) {
            try {
                getPackageManager()?.getPackagesForUid(uid) ?: emptyArray()
            } catch (e: Exception) {
                SystemLogger.warning("Failed to get packages for UID $uid", e)
                emptyArray()
            }
        }
    }

    /** Waits for a system service to become available, with retries. */
    private fun waitForSystemService(name: String): IBinder? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return ServiceManager.waitForService(name)
        }
        // Fallback for older Android versions.
        repeat(70) {
            val service = ServiceManager.getService(name)
            if (service != null) return service
            Thread.sleep(500)
        }
        SystemLogger.error("Failed to get system service after multiple retries: $name")
        return null
    }

    private enum class RuleType {
        EXACT,
        WILDCARD,
        ALL,
    }

    private data class PackageRule(val raw: String, val type: RuleType) {
        fun matches(packageName: String): Boolean {
            return when (type) {
                RuleType.EXACT -> raw == packageName
                RuleType.WILDCARD -> wildcardMatches(raw, packageName)
                RuleType.ALL -> true
            }
        }
    }
}
