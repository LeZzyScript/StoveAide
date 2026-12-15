package com.example.stoveaide.views

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.Html
import android.text.TextWatcher
import android.text.method.HideReturnsTransformationMethod
import android.text.method.PasswordTransformationMethod
import android.util.Patterns
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.example.stoveaide.R
import com.example.stoveaide.data.OtpManager
import com.example.stoveaide.databinding.ActivityRegisterBinding
import com.example.stoveaide.utils.PasswordValidationResult
import com.example.stoveaide.utils.PasswordValidator

class RegisterActivity : AppCompatActivity() {

    private lateinit var binding: ActivityRegisterBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityRegisterBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // Format footer link
        binding.tvLoginLink.text = Html.fromHtml(
            "Already have an account? <font color='#38A1FF'>Log in</font>",
            Html.FROM_HTML_MODE_LEGACY
        )

        binding.btnBack.setOnClickListener {
            finish()
        }

        binding.tvLoginLink.setOnClickListener {
            startActivity(Intent(this, LoginActivity::class.java))
            finish()
        }

        setupPasswordLiveValidation()
        clearErrorOnType(binding.etFirstName, binding.tvFirstNameError)
        clearErrorOnType(binding.etLastName, binding.tvLastNameError)
        clearErrorOnType(binding.etEmail, binding.tvEmailError)
        clearErrorOnType(binding.etPassword, binding.tvPasswordError)
        clearErrorOnType(binding.etConfirmPassword, binding.tvConfirmPasswordError)

        binding.cbShowPassword.setOnCheckedChangeListener { _, isChecked ->
            togglePasswordVisibility(binding.etPassword, isChecked)
        }
        binding.cbShowConfirmPassword.setOnCheckedChangeListener { _, isChecked ->
            togglePasswordVisibility(binding.etConfirmPassword, isChecked)
        }

        binding.btnSubmitRegister.setOnClickListener {
            initiateRegistration()
        }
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

    private fun clearAllErrors() {
        clearFieldError(binding.etFirstName, binding.tvFirstNameError)
        clearFieldError(binding.etLastName, binding.tvLastNameError)
        clearFieldError(binding.etEmail, binding.tvEmailError)
        clearFieldError(binding.etPassword, binding.tvPasswordError)
        clearFieldError(binding.etConfirmPassword, binding.tvConfirmPasswordError)
    }

    private fun setupPasswordLiveValidation() {
        binding.etPassword.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val password = s?.toString() ?: ""
                val result = PasswordValidator.validate(password)
                updateRuleIndicators(result)
            }
            override fun afterTextChanged(s: Editable?) {}
        })
    }

    private fun updateRuleIndicators(result: PasswordValidationResult) {
        updateSingleRule(binding.ivRuleLength, binding.tvRuleLength, result.hasMinLength)
        updateSingleRule(binding.ivRuleUpper, binding.tvRuleUpper, result.hasUppercase)
        updateSingleRule(binding.ivRuleLower, binding.tvRuleLower, result.hasLowercase)
        updateSingleRule(binding.ivRuleDigit, binding.tvRuleDigit, result.hasDigit)
        updateSingleRule(binding.ivRuleSymbol, binding.tvRuleSymbol, result.hasSpecialChar)
    }

    private fun updateSingleRule(icon: ImageView, label: TextView, isSatisfied: Boolean) {
        val colorRes = if (isSatisfied) R.color.rule_valid else R.color.rule_invalid
        val iconRes = if (isSatisfied) R.drawable.ic_check_circle else R.drawable.ic_circle_dot
        val color = ContextCompat.getColor(this, colorRes)

        icon.setImageResource(iconRes)
        label.setTextColor(color)
    }

    private fun initiateRegistration() {
        clearAllErrors()

        val firstName = binding.etFirstName.text.toString().trim()
        val lastName = binding.etLastName.text.toString().trim()
        val fullName = if (firstName.isNotBlank() && lastName.isNotBlank()) {
            "$firstName $lastName"
        } else {
            ""
        }
        val email = binding.etEmail.text.toString().trim()
        val password = binding.etPassword.text.toString()
        val confirmPassword = binding.etConfirmPassword.text.toString()

        var firstInvalidField: EditText? = null

        if (firstName.isEmpty()) {
            showFieldError(binding.etFirstName, binding.tvFirstNameError, "First name is required.")
            if (firstInvalidField == null) firstInvalidField = binding.etFirstName
        }

        if (lastName.isEmpty()) {
            showFieldError(binding.etLastName, binding.tvLastNameError, "Last name is required.")
            if (firstInvalidField == null) firstInvalidField = binding.etLastName
        }

        if (email.isEmpty()) {
            showFieldError(binding.etEmail, binding.tvEmailError, "Email address is required.")
            if (firstInvalidField == null) firstInvalidField = binding.etEmail
        } else if (!Patterns.EMAIL_ADDRESS.matcher(email).matches()) {
            showFieldError(binding.etEmail, binding.tvEmailError, "Please enter a valid email address.")
            if (firstInvalidField == null) firstInvalidField = binding.etEmail
        }

        val validationResult = PasswordValidator.validate(password)
        if (password.isEmpty()) {
            showFieldError(binding.etPassword, binding.tvPasswordError, "Password is required.")
            if (firstInvalidField == null) firstInvalidField = binding.etPassword
        } else if (!validationResult.isValid) {
            val errorMsg = PasswordValidator.getErrorMessage(validationResult)
                ?: "Password does not meet all requirements."
            showFieldError(binding.etPassword, binding.tvPasswordError, errorMsg)
            if (firstInvalidField == null) firstInvalidField = binding.etPassword
        }

        if (confirmPassword.isEmpty()) {
            showFieldError(
                binding.etConfirmPassword,
                binding.tvConfirmPasswordError,
                "Please confirm your password."
            )
            if (firstInvalidField == null) firstInvalidField = binding.etConfirmPassword
        } else if (password != confirmPassword) {
            showFieldError(
                binding.etConfirmPassword,
                binding.tvConfirmPasswordError,
                "Passwords do not match."
            )
            if (firstInvalidField == null) firstInvalidField = binding.etConfirmPassword
        }

        if (firstInvalidField != null) {
            firstInvalidField.requestFocus()
            return
        }

        setLoading(true)

        val timeoutHandler = Handler(Looper.getMainLooper())
        val timeoutRunnable = Runnable {
            setLoading(false)
            showFieldError(
                binding.etEmail,
                binding.tvEmailError,
                "Verification request timed out. Please try again."
            )
        }
        timeoutHandler.postDelayed(timeoutRunnable, 60_000)

        OtpManager.generateAndSendOtp(
            email = email,
            purpose = OtpManager.PURPOSE_REGISTRATION
        ) { success, _, error ->
            timeoutHandler.removeCallbacks(timeoutRunnable)
            setLoading(false)
            if (success) {
                val otpIntent = Intent(this, OtpVerificationActivity::class.java).apply {
                    putExtra(OtpVerificationActivity.EXTRA_EMAIL, email)
                    putExtra(OtpVerificationActivity.EXTRA_PURPOSE, OtpManager.PURPOSE_REGISTRATION)
                    putExtra(OtpVerificationActivity.EXTRA_FULL_NAME, fullName)
                    putExtra(OtpVerificationActivity.EXTRA_PASSWORD, password)
                }
                startActivity(otpIntent)
            } else {
                showFieldError(
                    binding.etEmail,
                    binding.tvEmailError,
                    error?.ifBlank { null } ?: "Failed to send verification code. Please check your email."
                )
            }
        }
    }

    private fun setLoading(isLoading: Boolean) {
        if (isLoading) {
            binding.progressBar.visibility = View.VISIBLE
            binding.btnSubmitRegister.visibility = View.INVISIBLE
        } else {
            binding.progressBar.visibility = View.GONE
            binding.btnSubmitRegister.visibility = View.VISIBLE
        }
    }
}
