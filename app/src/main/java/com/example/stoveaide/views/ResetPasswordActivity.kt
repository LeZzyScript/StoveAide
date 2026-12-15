package com.example.stoveaide.views

import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.text.method.HideReturnsTransformationMethod
import android.text.method.PasswordTransformationMethod
import android.view.View
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.example.stoveaide.R
import com.example.stoveaide.data.FirestoreManager
import com.example.stoveaide.data.LocalAuthManager
import com.example.stoveaide.databinding.ActivityResetPasswordBinding
import com.example.stoveaide.utils.PasswordValidator

class ResetPasswordActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_EMAIL = "extra_email"
    }

    private lateinit var binding: ActivityResetPasswordBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityResetPasswordBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.btnBack.setOnClickListener { finish() }

        clearErrorOnType(binding.etPassword, binding.tvPasswordError)
        clearErrorOnType(binding.etConfirmPassword, binding.tvConfirmPasswordError)

        binding.cbShowPassword.setOnCheckedChangeListener { _, isChecked ->
            togglePasswordVisibility(binding.etPassword, isChecked)
        }
        binding.cbShowConfirmPassword.setOnCheckedChangeListener { _, isChecked ->
            togglePasswordVisibility(binding.etConfirmPassword, isChecked)
        }

        binding.btnResetPassword.setOnClickListener { resetPassword() }
    }

    private fun togglePasswordVisibility(input: EditText, show: Boolean) {
        val pos = input.selectionEnd.coerceAtLeast(0)
        input.transformationMethod = if (show) {
            HideReturnsTransformationMethod.getInstance()
        } else {
            PasswordTransformationMethod.getInstance()
        }
        input.setSelection(pos.coerceAtMost(input.text?.length ?: 0))
    }

    private fun clearErrorOnType(input: EditText, errorView: TextView) {
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (errorView.visibility == View.VISIBLE) {
                    clearFieldError(input, errorView)
                }
            }
            override fun afterTextChanged(s: Editable?) {}
        })
    }

    private fun showFieldError(input: EditText, errorView: TextView, message: String) {
        input.setBackgroundResource(R.drawable.bg_input_outlined_error)
        errorView.text = message
        errorView.visibility = View.VISIBLE
    }

    private fun clearFieldError(input: EditText, errorView: TextView) {
        input.setBackgroundResource(R.drawable.bg_input_outlined)
        errorView.text = ""
        errorView.visibility = View.GONE
    }

    private fun resetPassword() {
        clearFieldError(binding.etPassword, binding.tvPasswordError)
        clearFieldError(binding.etConfirmPassword, binding.tvConfirmPasswordError)

        val password = binding.etPassword.text.toString()
        val confirmPassword = binding.etConfirmPassword.text.toString()
        val validationResult = PasswordValidator.validate(password)

        var hasError = false
        if (password.isEmpty()) {
            showFieldError(binding.etPassword, binding.tvPasswordError, "New password is required.")
            hasError = true
        } else if (!validationResult.isValid) {
            val errorMessage = PasswordValidator.getErrorMessage(validationResult)
                ?: "Password does not meet all requirements."
            showFieldError(binding.etPassword, binding.tvPasswordError, errorMessage)
            hasError = true
        }

        if (confirmPassword.isEmpty()) {
            showFieldError(binding.etConfirmPassword, binding.tvConfirmPasswordError, "Please confirm your new password.")
            hasError = true
        } else if (password != confirmPassword) {
            showFieldError(binding.etConfirmPassword, binding.tvConfirmPasswordError, "Passwords do not match.")
            hasError = true
        }

        if (hasError) return

        val email = intent.getStringExtra(EXTRA_EMAIL).orEmpty()
        if (email.isBlank()) {
            showFieldError(
                binding.etPassword,
                binding.tvPasswordError,
                "Please start the password reset process again."
            )
            return
        }

        setLoading(true)
        val localAuth = LocalAuthManager(this)
        localAuth.updatePassword(email, password)
        localAuth.authenticate(email, password)

        val auth = FirestoreManager.auth
        val currentUser = auth?.currentUser
        if (currentUser != null && currentUser.email.equals(email, ignoreCase = true)) {
            currentUser.updatePassword(password)
                .addOnCompleteListener {
                    finalizeResetPassword(email)
                }
        } else if (auth != null) {
            auth.sendPasswordResetEmail(email)
            finalizeResetPassword(email)
        } else {
            finalizeResetPassword(email)
        }
    }

    private fun finalizeResetPassword(email: String) {
        val localAuth = LocalAuthManager(this)
        localAuth.setCurrentEmail(email)

        FirestoreManager.loadCurrentUserProfile(this) { profile ->
            localAuth.saveUserProfile(profile)
        }

        setLoading(false)
        val dashboardIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        }
        startActivity(dashboardIntent)
        finish()
    }

    private fun setLoading(isLoading: Boolean) {
        binding.progressBar.visibility = if (isLoading) View.VISIBLE else View.GONE
        binding.btnResetPassword.visibility = if (isLoading) View.INVISIBLE else View.VISIBLE
    }
}
