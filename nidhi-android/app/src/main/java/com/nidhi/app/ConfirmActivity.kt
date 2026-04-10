package com.nidhi.app

import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.snackbar.Snackbar
import com.nidhi.app.databinding.ActivityConfirmBinding
import kotlinx.coroutines.launch

class ConfirmActivity : AppCompatActivity() {

    private lateinit var binding: ActivityConfirmBinding
    private val viewModel: ConfirmViewModel by viewModels()
    private var fingerprintVerified = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityConfirmBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val recipient    = intent.getStringExtra("recipient") ?: "Unknown"
        val amount       = intent.getStringExtra("formattedAmount") ?: "--"
        val confirmText  = intent.getStringExtra("confirmationText") ?: ""
        val sigPayload   = intent.getStringExtra("signingPayload") ?: ""
        val privateKey   = intent.getStringExtra("privateKeyBase64") ?: ""
        val txId         = intent.getStringExtra("txId") ?: ""
        val deviceId     = intent.getStringExtra("deviceId") ?: ""
        val nonce        = intent.getStringExtra("nonce") ?: ""
        val expiresAtMs  = intent.getLongExtra("expiresAtMs", 0L)
        val sources      = intent.getStringArrayExtra("sourcesActive") ?: emptyArray()

        viewModel.setPending(txId, deviceId, nonce, sigPayload, privateKey)

        binding.tvRecipient.text  = recipient
        binding.tvAmount.text     = amount
        binding.tvConfirmText.text = confirmText

        val expiresIn = ((expiresAtMs - System.currentTimeMillis()) / 1000).coerceAtLeast(0)
        binding.tvExpiry.text = "Expires in ${expiresIn}s"

        bindEntropyChips(sources.toList())

        // ---- Fingerprint Verification ----
        binding.btnFingerprint.setOnClickListener { startFingerprintVerification() }
        binding.btnConfirm.isEnabled = false
        binding.btnConfirm.alpha = 0.5f

        binding.btnConfirm.setOnClickListener { 
            if (fingerprintVerified) {
                viewModel.confirm()
            } else {
                Snackbar.make(binding.root, "Please verify with your fingerprint first", Snackbar.LENGTH_SHORT).show()
            }
        }
        binding.btnCancel.setOnClickListener { finish() }

        lifecycleScope.launch {
            viewModel.state.collect { state ->
                when (state) {
                    is ConfirmState.Idle    -> showIdle()
                    is ConfirmState.Loading -> showLoading()
                    is ConfirmState.Success -> {
                        showIdle()
                        startActivity(Intent(this@ConfirmActivity, SuccessActivity::class.java).apply {
                            putExtra("referenceNumber",  state.result.referenceNumber)
                            putExtra("recipient",        state.result.recipient)
                            putExtra("formattedAmount",  state.result.formattedAmount)
                            putExtra("seedHex",          state.result.seedHex)
                            putExtra("responseTimeMs",   state.result.responseTimeMs)
                            putExtra("sourcesActive",    state.result.sourcesActive.toTypedArray())
                            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP
                        })
                        viewModel.reset()
                        finish()
                    }
                    is ConfirmState.Error -> {
                        showIdle()
                        showErrorDialog(state.message)
                        viewModel.reset()
                    }
                }
            }
        }
    }

    private fun startFingerprintVerification() {
        // Check if biometric authentication is available
        val biometricManager = BiometricManager.from(this)
        when (biometricManager.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.BIOMETRIC_WEAK)) {
            BiometricManager.BIOMETRIC_SUCCESS -> {
                showBiometricPrompt()
            }
            BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE -> {
                showFingerprintError("No biometric hardware available on this device")
                binding.btnFingerprint.isEnabled = false
            }
            BiometricManager.BIOMETRIC_ERROR_HW_UNAVAILABLE -> {
                showFingerprintError("Biometric hardware is currently unavailable")
            }
            BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED -> {
                showFingerprintError("No fingerprints enrolled. Please set up fingerprint in device settings.")
            }
            else -> {
                showFingerprintError("Biometric authentication not available")
            }
        }
    }

    private fun showBiometricPrompt() {
        val executor = ContextCompat.getMainExecutor(this)
        val biometricPrompt = BiometricPrompt(this, executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    super.onAuthenticationSucceeded(result)
                    fingerprintVerified = true
                    binding.tvFingerprintStatus.text = "✓ Fingerprint Verified"
                    binding.tvFingerprintStatus.setTextColor(getColor(R.color.accent))
                    binding.btnFingerprint.text = "✓ VERIFIED"
                    binding.btnFingerprint.isEnabled = false
                    
                    binding.tvFingerprintResult.text = "Authentication Successful!"
                    binding.tvFingerprintResult.setTextColor(getColor(R.color.accent))
                    binding.tvFingerprintResult.visibility = View.VISIBLE
                    
                    // Enable confirm button
                    binding.btnConfirm.isEnabled = true
                    binding.btnConfirm.alpha = 1f
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    super.onAuthenticationError(errorCode, errString)
                    if (errorCode != BiometricPrompt.ERROR_USER_CANCELED) {
                        binding.tvFingerprintResult.text = "❌ Error: $errString"
                        binding.tvFingerprintResult.setTextColor(getColor(R.color.error))
                        binding.tvFingerprintResult.visibility = View.VISIBLE
                    }
                    fingerprintVerified = false
                    binding.btnConfirm.isEnabled = false
                    binding.btnConfirm.alpha = 0.5f
                }

                override fun onAuthenticationFailed() {
                    super.onAuthenticationFailed()
                    binding.tvFingerprintResult.text = "❌ Fingerprint not recognized. Try again."
                    binding.tvFingerprintResult.setTextColor(getColor(R.color.error))
                    binding.tvFingerprintResult.visibility = View.VISIBLE
                    fingerprintVerified = false
                    binding.btnConfirm.isEnabled = false
                    binding.btnConfirm.alpha = 0.5f
                }
            })

        val promptInfo = BiometricPrompt.PromptInfo.Builder()
            .setTitle("Verify Transaction")
            .setSubtitle("Authenticate with your fingerprint")
            .setDescription("Touch the fingerprint sensor to verify this payment")
            .setNegativeButtonText("Cancel")
            .build()

        biometricPrompt.authenticate(promptInfo)
    }

    private fun showFingerprintError(message: String) {
        binding.tvFingerprintResult.text = "❌ $message"
        binding.tvFingerprintResult.setTextColor(getColor(R.color.error))
        binding.tvFingerprintResult.visibility = View.VISIBLE
    }

    private fun bindEntropyChips(sources: List<String>) {
        binding.chipTrng.alpha    = if (sources.contains("TRNG")) 1f else 0.3f
        binding.chipInsect.alpha  = if (sources.contains("INSECT")) 1f else 0.3f
        binding.chipThermal.alpha = if (sources.contains("THERMAL")) 1f else 0.3f
        binding.chipJitter.alpha  = if (sources.contains("JITTER")) 1f else 0.3f
        binding.chipClient.alpha  = if (sources.contains("CLIENT")) 1f else 0.3f
    }

    private fun showIdle() {
        binding.progressBar.visibility = View.GONE
        if (fingerprintVerified) {
            binding.btnConfirm.isEnabled = true
            binding.btnConfirm.alpha = 1f
        }
    }

    private fun showLoading() {
        binding.progressBar.visibility = View.VISIBLE
        binding.btnConfirm.isEnabled = false
        binding.btnFingerprint.isEnabled = false
    }

    private fun showErrorDialog(rawMessage: String) {
        val (title, message) = when {
            rawMessage.contains("expired", ignoreCase = true) ||
            rawMessage.contains("EXPIRED", ignoreCase = true) ||
            rawMessage.contains("CHALLENGE_EXPIRED", ignoreCase = true) ||
            rawMessage.contains("TTL_EXPIRED", ignoreCase = true) ->
                "Session Expired" to
                    "The confirmation window closed before you tapped Confirm. Please go back and try again."

            rawMessage.contains("Insufficient balance", ignoreCase = true) ||
            rawMessage.contains("INSUFFICIENT", ignoreCase = true) ->
                "Insufficient Funds" to
                    "Your account does not have enough balance for this transfer.\nPlease contact your bank manager to add funds."

            rawMessage.contains("Sender account not found", ignoreCase = true) ||
            rawMessage.contains("SENDER_NOT_FOUND", ignoreCase = true) ->
                "Account Not Found" to
                    "Your bank account could not be found. Please ensure your device is registered with the bank."

            rawMessage.contains("not found", ignoreCase = true) ||
            rawMessage.contains("RECIPIENT", ignoreCase = true) ->
                "Recipient Not Found" to
                    "The person you are sending money to is not registered in this bank."

            rawMessage.contains("suspended", ignoreCase = true) ||
            rawMessage.contains("INACTIVE", ignoreCase = true) ->
                "Account Suspended" to
                    "Your account has been suspended. Please contact your bank manager."

            rawMessage.contains("signature", ignoreCase = true) ||
            rawMessage.contains("INVALID_SIG", ignoreCase = true) ->
                "Security Check Failed" to
                    "Transaction signature was invalid. Please restart the app and try again."

            rawMessage.contains("unreachable", ignoreCase = true) ||
            rawMessage.contains("unavailable", ignoreCase = true) ->
                "Server Unavailable" to
                    "Cannot reach the bank server right now. Please check your connection and try again."

            else ->
                "Transaction Failed" to rawMessage
        }

        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton("OK") { _, _ -> finish() }
            .setCancelable(false)
            .show()
    }
}
