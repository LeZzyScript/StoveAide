package com.example.stoveaide.views

import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.Html
import android.text.TextWatcher
import android.text.method.HideReturnsTransformationMethod
import android.text.method.PasswordTransformationMethod
import android.util.Patterns
import android.view.View
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.example.stoveaide.R
import com.example.stoveaide.data.FirestoreManager
import com.example.stoveaide.data.LocalAuthManager
import com.example.stoveaide.databinding.ActivityLoginBinding
import com.google.firebase.auth.FirebaseAuthInvalidCredentialsException
import com.google.firebase.auth.FirebaseAuthInvalidUserException

class LoginActivity : AppCompatActivity() {

    private lateinit var binding: ActivityLoginBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityLoginBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // Format footer link text
        binding.tvRegisterLink.text = Html.fromHtml(
            "New here? <font color='#38A1FF'>Create an account</font>",
            Html.FROM_HTML_MODE_LEGACY
        )

        binding.btnBack.setOnClickListener {
            finish()
        }

        binding.tvRegisterLink.setOnClickListener {
            startActivity(Intent(this, RegisterActivity::class.java))
            finish()
        }

        binding.tvForgotPassword.setOnClickListener {
            startActivity(Intent(this, ForgotPasswordActivity::class.java))
        }

        clearErrorOnType(binding.etEmail, binding.tvEmailError)
        clearErrorOnType(binding.etPassword, binding.tvPasswordError)

        binding.cbShowPassword.setOnCheckedChangeListener { _, isChecked ->
            togglePasswordVisibility(binding.etPassword, isChecked)
        }

        binding.btnSubmitLogin.setOnClickListener {
            performLogin()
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
        clearFieldError(binding.etEmail, binding.tvEmailError)
        clearFieldError(binding.etPassword, binding.tvPasswordError)
    }

    private fun performLogin() {
        clearAllErrors()

        val email = binding.etEmail.text.toString().trim()
        val password = binding.etPassword.text.toString()

        var hasError = false

        if (email.isEmpty()) {
            showFieldError(binding.etEmail, binding.tvEmailError, "Email address is required.")
            hasError = true
        } else if (!Patterns.EMAIL_ADDRESS.matcher(email).matches()) {
            showFieldError(binding.etEmail, binding.tvEmailError, "Please enter a valid email address.")
            hasError = true
        }

        if (password.isEmpty()) {
            showFieldError(binding.etPassword, binding.tvPasswordError, "Password is required.")
            hasError = true
        }

        if (hasError) return

        setLoading(true)
        val auth = FirestoreManager.auth
        if (auth == null) {
            setLoading(false)
            showFieldError(
                binding.etPassword,
                binding.tvPasswordError,
                "Authentication service is currently unavailable."
            )
            return
        }

        auth.signInWithEmailAndPassword(email, password)
            .addOnCompleteListener { task ->
                if (task.isSuccessful) {
                    val localAuth = LocalAuthManager(this)
                    localAuth.updatePassword(email, password)
                    localAuth.authenticate(email, password)
                    localAuth.setCurrentEmail(email)

                    // Pre-cache profile so MainActivity and DashboardFragment load it instantly
                    FirestoreManager.loadCurrentUserProfile(this) { profile ->
                        localAuth.saveUserProfile(profile)
                    }

                    setLoading(false)
                    startActivity(Intent(this, MainActivity::class.java))
                    finishAffinity()
                } else {
                    setLoading(false)
                    val exception = task.exception
                    when (exception) {
                        is FirebaseAuthInvalidUserException -> {
                            showFieldError(
                                binding.etEmail,
                                binding.tvEmailError,
                                "No account found with this email address."
                            )
                        }
                        is FirebaseAuthInvalidCredentialsException -> {
                            val code = exception.errorCode
                            if (code == "ERROR_INVALID_EMAIL") {
                                showFieldError(
                                    binding.etEmail,
                                    binding.tvEmailError,
                                    "The email address format is invalid."
                                )
                            } else if (code == "ERROR_WRONG_PASSWORD") {
                                showFieldError(
                                    binding.etPassword,
                                    binding.tvPasswordError,
                                    "Incorrect password. Please try again."
                                )
                            } else {
                                showFieldError(
                                    binding.etEmail,
                                    binding.tvEmailError,
                                    "Incorrect email or password."
                                )
                                showFieldError(
                                    binding.etPassword,
                                    binding.tvPasswordError,
                                    "Incorrect email or password."
                                )
                            }
                        }
                        else -> {
                            val reason = exception?.localizedMessage
                                ?: "Login failed. Please check your email and password."
                            showFieldError(binding.etPassword, binding.tvPasswordError, reason)
                        }
                    }
                }
            }
    }

    private fun setLoading(isLoading: Boolean) {
        if (isLoading) {
            binding.progressBar.visibility = View.VISIBLE
            binding.btnSubmitLogin.visibility = View.INVISIBLE
        } else {
            binding.progressBar.visibility = View.GONE
            binding.btnSubmitLogin.visibility = View.VISIBLE
        }
    }
}
