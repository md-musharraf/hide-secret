package com.example.secretvault.security

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import com.example.secretvault.applock.AppLockManager
import com.example.secretvault.cache.VaultMemoryCache
import com.example.secretvault.model.IntruderLog
import com.example.secretvault.model.VaultMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import javax.crypto.SecretKey

class SecurityManager(private val context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("vault_sec_prefs", Context.MODE_PRIVATE)

    companion object {
        private const val KEY_PIN_HASH = "sec_pin_hash"
        private const val KEY_PIN_SALT = "sec_pin_salt"
        private const val KEY_PIN_LENGTH = "sec_pin_length"
        private const val KEY_WRAPPED_MASTER_DEK = "sec_wrapped_master_dek"
        private const val KEY_WRAPPED_RECOVERY_DEK = "sec_wrapped_recovery_dek"

        private const val KEY_DECOY_PIN_HASH = "sec_decoy_hash"
        private const val KEY_DECOY_PIN_SALT = "sec_decoy_salt"
        private const val KEY_DECOY_PIN_LENGTH = "sec_decoy_length"
        private const val KEY_WRAPPED_DECOY_DEK = "sec_wrapped_decoy_dek"

        private const val KEY_SEC_QUESTION = "sec_question"
        private const val KEY_SEC_ANSWER_HASH = "sec_answer_hash"
        private const val KEY_SEC_ANSWER_SALT = "sec_answer_salt"
        private const val KEY_FAILED_ATTEMPTS = "sec_failed_attempts"
        private const val KEY_INTRUDER_LOGS = "intruder_logs_json"

        private const val KEY_CALCULATOR_DISGUISE = "pref_calculator_disguise"
        private const val KEY_BIOMETRIC_ENABLED = "pref_biometric_enabled"
        private const val KEY_FLIP_TO_LOCK = "pref_flip_lock"
        private const val KEY_SHAKE_TO_LOCK = "pref_shake_lock"
        private const val KEY_SCREENSHOT_BLOCK = "pref_screenshot_block"
        private const val KEY_INTRUDER_CAPTURE = "pref_intruder_capture"
        private const val KEY_AUTO_LOCK_SECONDS = "pref_auto_lock_seconds"

        @Volatile
        private var INSTANCE: SecurityManager? = null

        fun getInstance(context: Context): SecurityManager {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: SecurityManager(context.applicationContext).also { INSTANCE = it }
            }
        }
    }

    private val _vaultModeFlow = MutableStateFlow(VaultMode.LOCKED)
    val vaultModeFlow: StateFlow<VaultMode> = _vaultModeFlow.asStateFlow()

    var currentMode: VaultMode = VaultMode.LOCKED
        private set(value) {
            field = value
            _vaultModeFlow.value = value
        }

    var activeSecretKey: SecretKey? = null
        private set

    fun isSetupComplete(): Boolean {
        return prefs.contains(KEY_PIN_HASH) && prefs.contains(KEY_PIN_SALT)
    }

    fun hasDecoyPin(): Boolean {
        return prefs.contains(KEY_DECOY_PIN_HASH)
    }

    fun getExpectedPinLengths(): Set<Int> {
        val lengths = mutableSetOf<Int>()
        val masterLen = prefs.getInt(KEY_PIN_LENGTH, 4)
        if (masterLen > 0) lengths.add(masterLen)
        if (hasDecoyPin()) {
            val decoyLen = prefs.getInt(KEY_DECOY_PIN_LENGTH, 4)
            if (decoyLen > 0) lengths.add(decoyLen)
        }
        return lengths
    }

    fun setupMasterPin(pin: String, question: String, answer: String) {
        val salt = CryptoEngine.generateSalt()
        val hash = CryptoEngine.hashPin(pin, salt)
        val saltB64 = Base64.encodeToString(salt, Base64.NO_WRAP)

        val normalizedAnswer = answer.trim().lowercase()
        val ansSalt = CryptoEngine.generateSalt()
        val ansHash = CryptoEngine.hashPin(normalizedAnswer, ansSalt)
        val ansSaltB64 = Base64.encodeToString(ansSalt, Base64.NO_WRAP)

        val masterDek = CryptoEngine.generateRandomKey()
        val pinKek = CryptoEngine.deriveKey(pin, salt)
        val wrappedDekB64 = Base64.encodeToString(CryptoEngine.wrapKey(masterDek, pinKek), Base64.NO_WRAP)

        val ansKek = CryptoEngine.deriveKey(normalizedAnswer, ansSalt)
        val wrappedRecoveryDekB64 = Base64.encodeToString(CryptoEngine.wrapKey(masterDek, ansKek), Base64.NO_WRAP)

        prefs.edit()
            .putString(KEY_PIN_HASH, hash)
            .putString(KEY_PIN_SALT, saltB64)
            .putInt(KEY_PIN_LENGTH, pin.length)
            .putString(KEY_WRAPPED_MASTER_DEK, wrappedDekB64)
            .putString(KEY_WRAPPED_RECOVERY_DEK, wrappedRecoveryDekB64)
            .putString(KEY_SEC_QUESTION, question.trim())
            .putString(KEY_SEC_ANSWER_HASH, ansHash)
            .putString(KEY_SEC_ANSWER_SALT, ansSaltB64)
            .putInt(KEY_FAILED_ATTEMPTS, 0)
            .apply()

        activeSecretKey = masterDek
        currentMode = VaultMode.MASTER
    }

    /**
     * Updates the Master PIN while preserving the existing Data Encryption Key (DEK)
     * and security recovery question/answer so previously encrypted files remain accessible.
     */
    fun changeMasterPin(newPin: String): Boolean {
        val currentDek = activeSecretKey ?: return false
        if (currentMode != VaultMode.MASTER) return false

        val newSalt = CryptoEngine.generateSalt()
        val newHash = CryptoEngine.hashPin(newPin, newSalt)
        val newSaltB64 = Base64.encodeToString(newSalt, Base64.NO_WRAP)

        val newPinKek = CryptoEngine.deriveKey(newPin, newSalt)
        val wrappedDekB64 = Base64.encodeToString(CryptoEngine.wrapKey(currentDek, newPinKek), Base64.NO_WRAP)

        prefs.edit()
            .putString(KEY_PIN_HASH, newHash)
            .putString(KEY_PIN_SALT, newSaltB64)
            .putInt(KEY_PIN_LENGTH, newPin.length)
            .putString(KEY_WRAPPED_MASTER_DEK, wrappedDekB64)
            .apply()

        return true
    }

    fun updateSecurityQuestion(question: String, answer: String): Boolean {
        val currentDek = activeSecretKey ?: return false
        if (currentMode != VaultMode.MASTER) return false

        val normalizedAnswer = answer.trim().lowercase()
        val ansSalt = CryptoEngine.generateSalt()
        val ansHash = CryptoEngine.hashPin(normalizedAnswer, ansSalt)
        val ansSaltB64 = Base64.encodeToString(ansSalt, Base64.NO_WRAP)

        val ansKek = CryptoEngine.deriveKey(normalizedAnswer, ansSalt)
        val wrappedRecoveryDekB64 = Base64.encodeToString(CryptoEngine.wrapKey(currentDek, ansKek), Base64.NO_WRAP)

        prefs.edit()
            .putString(KEY_SEC_QUESTION, question.trim())
            .putString(KEY_SEC_ANSWER_HASH, ansHash)
            .putString(KEY_SEC_ANSWER_SALT, ansSaltB64)
            .putString(KEY_WRAPPED_RECOVERY_DEK, wrappedRecoveryDekB64)
            .apply()

        return true
    }

    fun setupDecoyPin(pin: String): Boolean {
        // Ensure decoy PIN does not collide with Master PIN
        val masterSaltB64 = prefs.getString(KEY_PIN_SALT, null)
        val masterHash = prefs.getString(KEY_PIN_HASH, null)
        if (masterSaltB64 != null && masterHash != null) {
            val masterSalt = Base64.decode(masterSaltB64, Base64.NO_WRAP)
            if (CryptoEngine.constantTimeEquals(CryptoEngine.hashPin(pin, masterSalt), masterHash)) {
                return false
            }
        }

        val salt = CryptoEngine.generateSalt()
        val hash = CryptoEngine.hashPin(pin, salt)
        val saltB64 = Base64.encodeToString(salt, Base64.NO_WRAP)

        val decoyKek = CryptoEngine.deriveKey(pin, salt)
        // Preserve existing decoy DEK if already set, otherwise generate a new one
        val existingWrappedB64 = prefs.getString(KEY_WRAPPED_DECOY_DEK, null)
        val decoyDek = if (existingWrappedB64 != null && currentMode == VaultMode.DECOY && activeSecretKey != null) {
            activeSecretKey!!
        } else {
            CryptoEngine.generateRandomKey()
        }
        val wrappedDecoyB64 = Base64.encodeToString(CryptoEngine.wrapKey(decoyDek, decoyKek), Base64.NO_WRAP)

        prefs.edit()
            .putString(KEY_DECOY_PIN_HASH, hash)
            .putString(KEY_DECOY_PIN_SALT, saltB64)
            .putInt(KEY_DECOY_PIN_LENGTH, pin.length)
            .putString(KEY_WRAPPED_DECOY_DEK, wrappedDecoyB64)
            .apply()
        return true
    }

    fun removeDecoyPin() {
        prefs.edit()
            .remove(KEY_DECOY_PIN_HASH)
            .remove(KEY_DECOY_PIN_SALT)
            .remove(KEY_DECOY_PIN_LENGTH)
            .remove(KEY_WRAPPED_DECOY_DEK)
            .apply()
    }

    fun verifyPin(pin: String, recordFailure: Boolean = true): VaultMode {
        // Check Master PIN
        val masterSaltB64 = prefs.getString(KEY_PIN_SALT, null)
        val masterHash = prefs.getString(KEY_PIN_HASH, null)

        if (masterSaltB64 != null && masterHash != null) {
            val salt = Base64.decode(masterSaltB64, Base64.NO_WRAP)
            val hash = CryptoEngine.hashPin(pin, salt)
            if (CryptoEngine.constantTimeEquals(hash, masterHash)) {
                val kek = CryptoEngine.deriveKey(pin, salt)
                val wrappedB64 = prefs.getString(KEY_WRAPPED_MASTER_DEK, null)
                activeSecretKey = if (wrappedB64 != null) {
                    CryptoEngine.unwrapKey(Base64.decode(wrappedB64, Base64.NO_WRAP), kek)
                } else {
                    kek
                }
                currentMode = VaultMode.MASTER
                resetFailedAttempts()
                return VaultMode.MASTER
            }
        }

        // Check Decoy PIN
        val decoySaltB64 = prefs.getString(KEY_DECOY_PIN_SALT, null)
        val decoyHash = prefs.getString(KEY_DECOY_PIN_HASH, null)

        if (decoySaltB64 != null && decoyHash != null) {
            val salt = Base64.decode(decoySaltB64, Base64.NO_WRAP)
            val hash = CryptoEngine.hashPin(pin, salt)
            if (CryptoEngine.constantTimeEquals(hash, decoyHash)) {
                val kek = CryptoEngine.deriveKey(pin, salt)
                val wrappedB64 = prefs.getString(KEY_WRAPPED_DECOY_DEK, null)
                activeSecretKey = if (wrappedB64 != null) {
                    CryptoEngine.unwrapKey(Base64.decode(wrappedB64, Base64.NO_WRAP), kek)
                } else {
                    kek
                }
                currentMode = VaultMode.DECOY
                resetFailedAttempts()
                return VaultMode.DECOY
            }
        }

        if (recordFailure) {
            recordFailedAttempt(pin)
        }
        return VaultMode.LOCKED
    }

    private fun recordFailedAttempt(enteredPin: String) {
        val count = prefs.getInt(KEY_FAILED_ATTEMPTS, 0) + 1
        prefs.edit().putInt(KEY_FAILED_ATTEMPTS, count).apply()

        val log = IntruderLog(
            id = UUID.randomUUID().toString(),
            timestampMs = System.currentTimeMillis(),
            failedPinEntered = "*".repeat(enteredPin.length.coerceAtLeast(1)),
            attemptNumber = count
        )
        saveIntruderLog(log)
    }

    private fun resetFailedAttempts() {
        prefs.edit().putInt(KEY_FAILED_ATTEMPTS, 0).apply()
    }

    fun getFailedAttempts(): Int = prefs.getInt(KEY_FAILED_ATTEMPTS, 0)

    fun getSecurityQuestion(): String {
        return prefs.getString(KEY_SEC_QUESTION, "What is your security recovery answer?") ?: ""
    }

    fun recoverWithAnswer(answer: String, newPin: String): Boolean {
        val ansSaltB64 = prefs.getString(KEY_SEC_ANSWER_SALT, null) ?: return false
        val ansHash = prefs.getString(KEY_SEC_ANSWER_HASH, null) ?: return false

        val normalizedAnswer = answer.trim().lowercase()
        val ansSalt = Base64.decode(ansSaltB64, Base64.NO_WRAP)
        val hash = CryptoEngine.hashPin(normalizedAnswer, ansSalt)
        if (CryptoEngine.constantTimeEquals(hash, ansHash)) {
            val wrappedRecoveryB64 = prefs.getString(KEY_WRAPPED_RECOVERY_DEK, null)
            val masterDek = if (wrappedRecoveryB64 != null) {
                val ansKek = CryptoEngine.deriveKey(normalizedAnswer, ansSalt)
                CryptoEngine.unwrapKey(Base64.decode(wrappedRecoveryB64, Base64.NO_WRAP), ansKek)
            } else {
                CryptoEngine.generateRandomKey()
            }

            val masterSalt = CryptoEngine.generateSalt()
            val masterHash = CryptoEngine.hashPin(newPin, masterSalt)
            val masterSaltB64 = Base64.encodeToString(masterSalt, Base64.NO_WRAP)
            val newPinKek = CryptoEngine.deriveKey(newPin, masterSalt)
            val wrappedDekB64 = Base64.encodeToString(CryptoEngine.wrapKey(masterDek, newPinKek), Base64.NO_WRAP)

            prefs.edit()
                .putString(KEY_PIN_HASH, masterHash)
                .putString(KEY_PIN_SALT, masterSaltB64)
                .putInt(KEY_PIN_LENGTH, newPin.length)
                .putString(KEY_WRAPPED_MASTER_DEK, wrappedDekB64)
                .putInt(KEY_FAILED_ATTEMPTS, 0)
                .apply()

            activeSecretKey = masterDek
            currentMode = VaultMode.MASTER
            return true
        }
        return false
    }

    fun lockVault() {
        currentMode = VaultMode.LOCKED
        activeSecretKey = null
        VaultMemoryCache.clear()
        AppLockManager.getInstance(context).clearSessionUnlocks()
    }

    // Intruder Logs (JSON-backed)
    fun getIntruderLogs(): List<IntruderLog> {
        val raw = prefs.getString(KEY_INTRUDER_LOGS, "") ?: ""
        if (raw.isBlank()) return emptyList()
        return try {
            if (raw.trimStart().startsWith("[")) {
                val array = JSONArray(raw)
                val list = mutableListOf<IntruderLog>()
                for (i in 0 until array.length()) {
                    val obj = array.getJSONObject(i)
                    list.add(
                        IntruderLog(
                            id = obj.optString("id", UUID.randomUUID().toString()),
                            timestampMs = obj.optLong("timestampMs", 0L),
                            failedPinEntered = obj.optString("failedPinEntered", "****"),
                            attemptNumber = obj.optInt("attemptNumber", 1),
                            photoPath = obj.optString("photoPath").takeIf { it.isNotEmpty() }
                        )
                    )
                }
                list
            } else {
                // Legacy delimiter fallback
                raw.split(";;;").filter { it.isNotBlank() }.map { line ->
                    val parts = line.split(":::")
                    IntruderLog(
                        id = parts.getOrElse(0) { UUID.randomUUID().toString() },
                        timestampMs = parts.getOrElse(1) { "0" }.toLongOrNull() ?: 0L,
                        failedPinEntered = parts.getOrElse(2) { "****" },
                        attemptNumber = parts.getOrElse(3) { "1" }.toIntOrNull() ?: 1,
                        photoPath = parts.getOrNull(4)?.takeIf { it.isNotEmpty() }
                    )
                }
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun saveIntruderLog(log: IntruderLog) {
        val currentLogs = getIntruderLogs().toMutableList()
        currentLogs.add(0, log)
        val array = JSONArray()
        for (item in currentLogs.take(50)) {
            val obj = JSONObject().apply {
                put("id", item.id)
                put("timestampMs", item.timestampMs)
                put("failedPinEntered", item.failedPinEntered)
                put("attemptNumber", item.attemptNumber)
                put("photoPath", item.photoPath ?: "")
            }
            array.put(obj)
        }
        prefs.edit().putString(KEY_INTRUDER_LOGS, array.toString()).apply()
    }

    fun clearIntruderLogs() {
        prefs.edit().remove(KEY_INTRUDER_LOGS).apply()
    }

    // Disguise & Toggles
    var isCalculatorDisguise: Boolean
        get() = prefs.getBoolean(KEY_CALCULATOR_DISGUISE, true)
        set(value) = prefs.edit().putBoolean(KEY_CALCULATOR_DISGUISE, value).apply()

    var isBiometricEnabled: Boolean
        get() = prefs.getBoolean(KEY_BIOMETRIC_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_BIOMETRIC_ENABLED, value).apply()

    var isFlipToLockEnabled: Boolean
        get() = prefs.getBoolean(KEY_FLIP_TO_LOCK, true)
        set(value) = prefs.edit().putBoolean(KEY_FLIP_TO_LOCK, value).apply()

    var isShakeToLockEnabled: Boolean
        get() = prefs.getBoolean(KEY_SHAKE_TO_LOCK, true)
        set(value) = prefs.edit().putBoolean(KEY_SHAKE_TO_LOCK, value).apply()

    var isScreenshotBlocked: Boolean
        get() = prefs.getBoolean(KEY_SCREENSHOT_BLOCK, true)
        set(value) = prefs.edit().putBoolean(KEY_SCREENSHOT_BLOCK, value).apply()

    var isIntruderCaptureEnabled: Boolean
        get() = prefs.getBoolean(KEY_INTRUDER_CAPTURE, true)
        set(value) = prefs.edit().putBoolean(KEY_INTRUDER_CAPTURE, value).apply()

    /**
     * Background auto-lock timeout in seconds.
     * 0 = lock immediately on background, -1 = disabled, >0 = lock after N seconds in background.
     */
    var autoLockTimeoutSeconds: Int
        get() = prefs.getInt(KEY_AUTO_LOCK_SECONDS, 30)
        set(value) = prefs.edit().putInt(KEY_AUTO_LOCK_SECONDS, value).apply()
}
