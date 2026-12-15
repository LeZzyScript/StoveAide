package com.example.stoveaide.data

import android.os.Handler
import android.os.Looper
import android.util.Log
import com.google.firebase.database.DataSnapshot
import kotlin.random.Random

object OtpManager {
    private const val TAG = "OtpManager"
    const val PURPOSE_REGISTRATION = "REGISTRATION"
    const val PURPOSE_FORGOT_PASSWORD = "FORGOT_PASSWORD"

    // In-memory cache for instantaneous validation and offline reliability
    private val localOtpStore = mutableMapOf<String, OtpRecord>()

    data class OtpRecord(
        val email: String = "",
        val code: String = "",
        val purpose: String = "",
        val expiresAt: Long = 0L,
        val createdAt: Long = System.currentTimeMillis()
    )

    private fun sanitizeEmailDocId(email: String): String {
        return email.trim().lowercase()
            .replace(".", "_")
            .replace("@", "_at_")
            .replace("#", "_")
            .replace("$", "_")
            .replace("[", "_")
            .replace("]", "_")
    }

    /** Generates and persists an OTP before sending it and reporting success. */
    fun generateAndSendOtp(
        email: String,
        purpose: String,
        onComplete: (success: Boolean, code: String, error: String?) -> Unit
    ) {
        val sanitizedEmail = email.trim().lowercase()
        val code = String.format("%06d", Random.nextInt(100000, 1000000))
        val expiresAt = System.currentTimeMillis() + (10 * 60 * 1000) // 10 minutes validity

        val record = OtpRecord(
            email = sanitizedEmail,
            code = code,
            purpose = purpose,
            expiresAt = expiresAt,
            createdAt = System.currentTimeMillis()
        )

        // 1. Immediately store in fast memory cache
        localOtpStore[sanitizedEmail] = record

        // 2. Save to Realtime Database in the background (persists across restarts without Firestore)
        val rtdb = FirestoreManager.realtimeDatabase
        if (rtdb != null) {
            val docId = sanitizeEmailDocId(sanitizedEmail)
            rtdb.getReference("otp_verifications")
                .child(docId)
                .setValue(record)
                .addOnSuccessListener {
                    Log.d(TAG, "OTP synced to RTDB for $sanitizedEmail")
                }
                .addOnFailureListener { error ->
                    Log.e(TAG, "Failed to persist OTP to RTDB for $sanitizedEmail", error)
                }
        }

        // 3. Send email in background via single EmailSender path
        sendEmailViaBackground(sanitizedEmail, code, purpose, onComplete)
    }

    /**
     * Dispatches OTP email asynchronously via EmailSender (JavaMail SMTP).
     */
    private fun sendEmailViaBackground(
        toEmail: String,
        code: String,
        purpose: String,
        onComplete: (success: Boolean, code: String, error: String?) -> Unit
    ) {
        Log.d(TAG, "Dispatching OTP email to $toEmail | Purpose: $purpose via EmailSender")
        EmailSender.sendOtpEmail(toEmail, code, purpose) { success, err ->
            if (success) {
                Log.d(TAG, "OTP email successfully delivered to $toEmail")
            } else {
                Log.w(TAG, "Email dispatch result: $err")
                localOtpStore.remove(toEmail)
                FirestoreManager.realtimeDatabase?.getReference("otp_verifications")
                    ?.child(sanitizeEmailDocId(toEmail))?.removeValue()
            }
            Handler(Looper.getMainLooper()).post {
                onComplete(success, if (success) code else "", err)
            }
        }
    }

    /**
     * Verifies the 6-digit OTP entered by user.
     */
    fun verifyOtp(
        email: String,
        enteredCode: String,
        purpose: String,
        onResult: (isValid: Boolean, message: String) -> Unit
    ) {
        val sanitizedEmail = email.trim().lowercase()
        val cleanEnteredCode = enteredCode.trim()
        val mainHandler = Handler(Looper.getMainLooper())

        // 1. Immediate validation against fast memory cache
        val cached = localOtpStore[sanitizedEmail]
        if (cached != null) {
            if (System.currentTimeMillis() > cached.expiresAt) {
                mainHandler.post { onResult(false, "Verification code has expired. Please request a new one.") }
                return
            }
            if (cached.code == cleanEnteredCode && cached.purpose == purpose) {
                localOtpStore.remove(sanitizedEmail)

                // Clean up RTDB OTP record in background
                FirestoreManager.realtimeDatabase?.getReference("otp_verifications")
                    ?.child(sanitizeEmailDocId(sanitizedEmail))?.removeValue()

                mainHandler.post { onResult(true, "Verification successful!") }
                return
            } else if (cached.code != cleanEnteredCode) {
                mainHandler.post { onResult(false, "Incorrect verification code. Please check and try again.") }
                return
            }
        }

        // 2. Fallback to Realtime Database if not in memory
        val rtdb = FirestoreManager.realtimeDatabase
        if (rtdb == null) {
            mainHandler.post { onResult(false, "Invalid verification code. Please request a new one.") }
            return
        }

        val docId = sanitizeEmailDocId(sanitizedEmail)
        val otpRef = rtdb.getReference("otp_verifications").child(docId)
        otpRef.get()
            .addOnSuccessListener { snapshot ->
                validateStoredOtp(snapshot, sanitizedEmail, cleanEnteredCode, purpose, onResult)
            }
            .addOnFailureListener { error ->
                mainHandler.post { onResult(false, "Verification failed: ${error.localizedMessage}") }
            }
    }

    private fun validateStoredOtp(
        snapshot: DataSnapshot,
        email: String,
        enteredCode: String,
        purpose: String,
        onResult: (isValid: Boolean, message: String) -> Unit
    ) {
        val record = snapshot.getValue(OtpRecord::class.java)
        val errorMessage = when {
            record == null -> "No active verification code found for this email."
            System.currentTimeMillis() > record.expiresAt -> "Verification code has expired. Please request a new one."
            record.code != enteredCode -> "Incorrect verification code. Please try again."
            record.purpose != purpose -> "Verification code purpose mismatch."
            else -> null
        }

        if (errorMessage != null) {
            Handler(Looper.getMainLooper()).post { onResult(false, errorMessage) }
            return
        }

        snapshot.ref.removeValue()
        localOtpStore.remove(email)
        Handler(Looper.getMainLooper()).post { onResult(true, "Verified successfully!") }
    }
}
