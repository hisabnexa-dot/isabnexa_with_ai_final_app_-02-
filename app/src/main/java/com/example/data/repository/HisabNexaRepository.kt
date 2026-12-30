package com.example.data.repository

import android.content.Context
import android.net.Uri
import android.util.Log
import com.example.core.config.PreferencesManager
import com.example.core.config.SupabaseConfig
import com.example.core.model.*
import com.example.core.network.SupabaseClient
import com.example.core.util.CurrencyFormatter
import com.example.core.util.DateUtils
import com.example.core.util.InventoryValidationUtils
import com.example.core.util.PhoneUtils
import com.example.core.util.ProductSpecMeta
import com.example.core.util.ProductSpecUtils
import com.example.core.util.QrLoginPayloadParser
import kotlinx.coroutines.delay
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONObject
import retrofit2.HttpException
import retrofit2.Response
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class HisabNexaRepository(
    private val client: SupabaseClient,
    private val prefs: PreferencesManager
) {
    private val auth get() = client.authApi
    private val rest get() = client.restApi
    private val jsonMediaType = "application/json; charset=utf-8".toMediaTypeOrNull()

    private fun Response<Unit>.ensureSuccess(): Response<Unit> {
        if (!isSuccessful) throw HttpException(this)
        return this
    }

    private fun JSONObject.toJsonRequestBody(): okhttp3.RequestBody =
        toString().toRequestBody(jsonMediaType)

    private fun sanitizeServerErrorBody(raw: String, statusCode: Int?, fallback: String): String {
        val trimmed = raw.trim()
        if (trimmed.contains("over_email_send_rate_limit", ignoreCase = true) ||
            trimmed.contains("email rate limit exceeded", ignoreCase = true)
        ) {
            return "ইমেইল রেট লিমিট পূর্ণ হয়ে গেছে (429)। সমাধান: আপনার Supabase SQL Editor-এ আপডেট করা supabase/schema.sql আবার রান করুন, অথবা Supabase Dashboard → Authentication → Providers → Email → 'Confirm email' বন্ধ করুন।"
        }
        if (trimmed.contains("request header or cookie too large", ignoreCase = true)) {
            return "সার্ভার রিকোয়েস্ট হেডার বা কুকি বেশি বড় হয়ে গেছে (400)। অনুগ্রহ করে পুনরায় লগইন করুন; ব্রাউজারে হলে এই সাইটের কুকি/ক্যাশ ক্লিয়ার করে আবার চেষ্টা করুন।"
        }
        val looksHtml = trimmed.startsWith("<html", ignoreCase = true) ||
            trimmed.startsWith("<!doctype", ignoreCase = true) ||
            trimmed.contains("<title>", ignoreCase = true)
        if (looksHtml) {
            return "সার্ভার থেকে অস্থায়ী ত্রুটি এসেছে (${statusCode ?: "HTTP"})। অনুগ্রহ করে একটু পর আবার চেষ্টা করুন।"
        }
        return trimmed.ifBlank { fallback }
    }

    private fun isMissingRpcError(t: Throwable): Boolean {
        val msg = parseError(t).lowercase()
        return msg.contains("pgrst202") ||
            msg.contains("could not find the function") ||
            (t is HttpException && t.code() == 404)
    }

    private fun parseError(e: Throwable): String {
        if (!SupabaseConfig.isConfigured) {
            return "Supabase credentials missing. Add SUPABASE_URL and SUPABASE_ANON_KEY in AI Studio Secrets."
        }
        if (e is IllegalStateException && !e.message.isNullOrBlank()) {
            return e.message!!
        }
        if (e is HttpException) {
            val raw = runCatching { e.response()?.errorBody()?.string().orEmpty() }.getOrDefault("")
            return try {
                val obj = JSONObject(raw)
                val msg = obj.optString("message").ifBlank {
                    obj.optString("error_description").ifBlank {
                        obj.optString("msg").ifBlank { obj.optString("hint", "Request failed (${e.code()})") }
                    }
                }
                val details = obj.optString("details").takeIf { it.isNotBlank() && it != "null" }
                val code = obj.optString("code").takeIf { it.isNotBlank() && it != "null" }
                listOfNotNull(msg, details, code?.let { "[$it]" }).joinToString(" ")
            } catch (_: Exception) {
                sanitizeServerErrorBody(raw, e.code(), "Server error (${e.code()})")
            }
        }
        if (isConnectionOrPipeError(e)) {
            return "সার্ভারের সাথে সংযোগ বিচ্ছিন্ন হয়েছে। অনুগ্রহ করে ইন্টারনেট চেক করে আবার চেষ্টা করুন। (Connection interrupted)"
        }
        return e.localizedMessage ?: "Network error"
    }

    private fun isConnectionOrPipeError(t: Throwable): Boolean {
        var cur: Throwable? = t
        while (cur != null) {
            if (cur is IOException || cur is SocketException || cur is EOFException || cur is SocketTimeoutException) {
                return true
            }
            val msg = cur.message.orEmpty().lowercase()
            if (msg.contains("connection reset") ||
                msg.contains("broken pipe") ||
                msg.contains("econnreset") ||
                msg.contains("epipe") ||
                msg.contains("unexpected end of stream") ||
                msg.contains("stream was reset") ||
                msg.contains("software caused connection abort") ||
                msg.contains("connection closed") ||
                msg.contains("connection interrupted")
            ) {
                return true
            }
            cur = cur.cause
        }
        return false
    }

    private suspend fun <T> executeAuthWithRetry(
        maxAttempts: Int = 3,
        block: suspend () -> T
    ): T {
        var lastError: Throwable? = null
        val delays = longArrayOf(450L, 950L, 1600L)
        for (attempt in 0 until maxAttempts) {
            try {
                return block()
            } catch (e: Throwable) {
                lastError = e
                if (!isConnectionOrPipeError(e) || attempt >= maxAttempts - 1) {
                    throw e
                }
                client.resetAuthConnectionPool()
                delay(delays[attempt.coerceAtMost(delays.lastIndex)])
            }
        }
        throw lastError ?: IOException("Connection interrupted")
    }

    suspend fun ensureValidSession(): Boolean = client.ensureValidAccessToken()

    fun extractJwtUserId(jwt: String): String = client.extractJwtUserId(jwt)

    fun isAccessTokenUsableForUser(jwt: String, expectedUserId: String): Boolean =
        client.isAccessTokenUsableForUser(jwt, expectedUserId)

    fun resetConnectionPool() = client.resetConnectionPool()

    fun isAuthFailure(t: Throwable): Boolean {
        var cur: Throwable? = t
        while (cur != null) {
            if (cur is HttpException && cur.code() in listOf(401, 403)) return true
            val msg = cur.message.orEmpty().lowercase()
            if (msg.contains("session expired") ||
                msg.contains("session mismatch") ||
                msg.contains("jwt expired") ||
                msg.contains("invalid jwt") ||
                msg.contains("unauthorized") ||
                msg.contains("refresh_token_not_found") ||
                msg.contains("invalid refresh token")
            ) {
                return true
            }
            cur = cur.cause
        }
        return false
    }

    fun isTransientSyncMessage(raw: String?): Boolean {
        val msg = raw.orEmpty().lowercase()
        if (msg.isBlank()) return false
        return msg.contains("unable to resolve host") ||
            msg.contains("failed to connect") ||
            msg.contains("timeout") ||
            msg.contains("timed out") ||
            msg.contains("network") ||
            msg.contains("connection") ||
            msg.contains("reset") ||
            msg.contains("broken pipe") ||
            msg.contains("unexpected end of stream") ||
            msg.contains("stream was reset") ||
            msg.contains("software caused connection abort") ||
            msg.contains("eof") ||
            msg.contains("closed") ||
            msg.contains("refused") ||
            msg.contains("jwt") ||
            msg.contains("socket") ||
            msg.contains("ssl")
    }

    fun isTransientSyncFailure(t: Throwable): Boolean {
        var cur: Throwable? = t
        while (cur != null) {
            if (cur is java.io.IOException || cur is java.util.concurrent.TimeoutException) return true
            if (cur is HttpException && cur.code() in listOf(401, 408, 425, 429, 500, 502, 503, 504, 520, 522, 524)) {
                return true
            }
            if (isTransientSyncMessage(cur.message)) return true
            cur = cur.cause
        }
        return false
    }

    suspend fun signUpWithPhone(fullName: String, rawPhone: String, password: String): Result<AuthResponseDto> = runCatching {
        val trimmedName = fullName.trim()
        if (trimmedName.isBlank()) {
            throw IllegalStateException("Full name is required.")
        }
        val phone = PhoneUtils.normalize(rawPhone)
        if (!PhoneUtils.isValid(phone)) {
            throw IllegalStateException("Enter a valid phone number (e.g. 017XXXXXXXX).")
        }

        // Enforce unique phone number before signup
        val available = runCatching { rest.checkPhoneAvailable(mapOf("p_phone" to phone)) }.getOrDefault(true)
        if (!available) {
            throw IllegalStateException("An account with this phone number already exists.")
        }

        val authIdentifier = PhoneUtils.syntheticAuthIdentifier(phone)
        var body: AuthResponseDto? = null
        var retriedAfterDrop = false
        var lastErr: Throwable? = null

        // Preferred path: zero-email RPC bypasses Supabase Auth /signup confirmation emails
        // completely so over_email_send_rate_limit (429) can never occur.
        val rpcCreateResult = runCatching {
            rest.registerPhoneAccountNoEmail(
                mapOf(
                    "p_full_name" to trimmedName,
                    "p_phone" to phone,
                    "p_password" to password
                )
            )
        }
        if (rpcCreateResult.isSuccess) {
            val loginResp = executeAuthWithRetry {
                client.anonAuthApi.signIn(AuthSignInRequest(email = authIdentifier, password = password))
            }
            if (!loginResp.isSuccessful || loginResp.body()?.accessToken.isNullOrBlank()) {
                val errRaw = loginResp.errorBody()?.string().orEmpty()
                throw IllegalStateException(sanitizeServerErrorBody(errRaw, loginResp.code(), "Account created, but login failed. Please sign in."))
            }
            body = loginResp.body()
        } else {
            val rpcErr = rpcCreateResult.exceptionOrNull()!!
            if (!isMissingRpcError(rpcErr)) {
                throw IllegalStateException(parseError(rpcErr), rpcErr)
            }
        }

        if (body == null) {
            val signUpReq = AuthSignUpRequest(
                email = authIdentifier,
                password = password,
                data = mapOf("full_name" to trimmedName, "mobile_number" to phone)
            )
            for (attempt in 0 until 3) {
                try {
                    val resp = client.anonAuthApi.signUp(signUpReq)
                    if (!resp.isSuccessful) {
                        val errRaw = resp.errorBody()?.string().orEmpty()
                        val alreadyExists = errRaw.contains("already registered", ignoreCase = true) ||
                            errRaw.contains("already exists", ignoreCase = true)
                        if (alreadyExists && retriedAfterDrop) {
                            // Previous attempt created the user right before the connection dropped: auto-login cleanly
                            val loginResp = executeAuthWithRetry {
                                client.anonAuthApi.signIn(AuthSignInRequest(email = authIdentifier, password = password))
                            }
                            if (loginResp.isSuccessful && !loginResp.body()?.accessToken.isNullOrBlank()) {
                                body = loginResp.body()
                                break
                            }
                        }
                        if (alreadyExists) {
                            throw IllegalStateException("An account with this phone number already exists.")
                        }
                        if (resp.code() in setOf(502, 503, 504, 520, 522, 524) && attempt < 2) {
                            retriedAfterDrop = true
                            client.resetAuthConnectionPool()
                            delay(if (attempt == 0) 450L else 950L)
                            continue
                        }
                        throw IllegalStateException(sanitizeServerErrorBody(errRaw, resp.code(), "Registration failed"))
                    }
                    body = resp.body() ?: throw IllegalStateException("Empty auth response")
                    break
                } catch (e: Throwable) {
                    lastErr = e
                    if (!isConnectionOrPipeError(e) || attempt >= 2) {
                        throw e
                    }
                    retriedAfterDrop = true
                    client.resetAuthConnectionPool()
                    delay(if (attempt == 0) 450L else 950L)
                }
            }
        }

        var resolvedBody = body ?: throw (lastErr ?: IllegalStateException("Empty auth response"))
        if (resolvedBody.accessToken.isNullOrBlank()) {
            // Auto-confirm trigger enables immediate sign-in with zero OTP/verification
            val loginResp = executeAuthWithRetry {
                client.anonAuthApi.signIn(AuthSignInRequest(email = authIdentifier, password = password))
            }
            val loginBody = if (loginResp.isSuccessful) loginResp.body() else null
            if (loginBody?.accessToken != null) {
                resolvedBody = loginBody
            }
        }

        val token = resolvedBody.accessToken ?: throw IllegalStateException("Account created, but auto-login failed. Ensure supabase/schema.sql triggers are applied and Email Confirmations are off.")
        val uid = resolvedBody.user?.id ?: throw IllegalStateException("No user ID returned")
        prefs.saveSession(token, resolvedBody.refreshToken.orEmpty(), uid, phone)
        runCatching {
            rest.upsertProfile(
                mapOf(
                    "id" to uid,
                    "full_name" to trimmedName,
                    "mobile_number" to phone
                )
            )
        }
        resolvedBody
    }.recoverCatching { throw IllegalStateException(parseError(it), it) }

    suspend fun signInWithPhone(rawPhone: String, password: String): Result<AuthResponseDto> = runCatching {
        val phone = PhoneUtils.normalize(rawPhone)
        if (!PhoneUtils.isValid(phone)) {
            throw IllegalStateException("Enter a valid phone number.")
        }

        val syntheticId = PhoneUtils.syntheticAuthIdentifier(phone)
        var resp = executeAuthWithRetry {
            client.anonAuthApi.signIn(AuthSignInRequest(email = syntheticId, password = password))
        }
        if (!resp.isSuccessful && resp.code() in listOf(400, 401, 422)) {
            // Backwards compatibility for existing accounts whose phone was backfilled on auth.users.phone
            val phoneResp = runCatching {
                executeAuthWithRetry {
                    client.anonAuthApi.signInWithPhone(AuthPhoneSignInRequest(phone = phone, password = password))
                }
            }.getOrNull()
            if (phoneResp != null && phoneResp.isSuccessful) {
                resp = phoneResp
            }
        }

        if (!resp.isSuccessful) {
            if (resp.code() >= 500) {
                throw IllegalStateException("সার্ভার সাময়িকভাবে ব্যস্ত। অনুগ্রহ করে আবার চেষ্টা করুন। (${resp.code()})")
            }
            throw IllegalStateException("Invalid phone number or password.")
        }
        val body = resp.body() ?: throw IllegalStateException("Invalid login response")
        val token = body.accessToken ?: throw IllegalStateException("No session token returned")
        val uid = body.user?.id ?: throw IllegalStateException("No user ID returned")
        prefs.saveSession(token, body.refreshToken.orEmpty(), uid, phone)
        body
    }.recoverCatching { throw IllegalStateException(parseError(it), it) }

    /**
     * Authenticates a shop account using the anon auth client WITHOUT replacing the active session.
     * Lets the caller verify credentials and keep the current shop untouched if login fails.
     */
    suspend fun authenticateShopAccount(rawPhone: String, password: String): Result<Pair<String, AuthResponseDto>> = runCatching {
        val phone = PhoneUtils.normalize(rawPhone)
        if (!PhoneUtils.isValid(phone)) {
            throw IllegalStateException("সঠিক মোবাইল নম্বর দিন (যেমন 017XXXXXXXX)")
        }
        val syntheticId = PhoneUtils.syntheticAuthIdentifier(phone)
        var resp = executeAuthWithRetry {
            client.anonAuthApi.signIn(AuthSignInRequest(email = syntheticId, password = password))
        }
        if (!resp.isSuccessful && resp.code() in listOf(400, 401, 422)) {
            val phoneResp = runCatching {
                executeAuthWithRetry {
                    client.anonAuthApi.signInWithPhone(AuthPhoneSignInRequest(phone = phone, password = password))
                }
            }.getOrNull()
            if (phoneResp != null && phoneResp.isSuccessful) {
                resp = phoneResp
            }
        }
        if (!resp.isSuccessful) {
            if (resp.code() >= 500) {
                throw IllegalStateException("সার্ভার সাময়িকভাবে ব্যস্ত। অনুগ্রহ করে আবার চেষ্টা করুন। (${resp.code()})")
            }
            throw IllegalStateException("ভুল মোবাইল নম্বর বা পাসওয়ার্ড।")
        }
        val body = resp.body() ?: throw IllegalStateException("Invalid login response")
        if (body.accessToken.isNullOrBlank() || body.user?.id.isNullOrBlank()) {
            throw IllegalStateException("সেশন পাওয়া যায়নি।")
        }
        phone to body
    }.recoverCatching { throw IllegalStateException(parseError(it), it) }

    /**
     * Validates and rotates a saved shop account's refresh token without affecting the active session.
     */
    suspend fun refreshTokenDirect(refreshToken: String): Response<AuthResponseDto> =
        client.anonAuthApi.refreshToken(AuthRefreshRequest(refreshToken))

    suspend fun logout(revokeRemote: Boolean = true) {
        if (revokeRemote) {
            runCatching { auth.logout() }
        }
        prefs.clearSession()
    }

    suspend fun isSuperAdminInitialized(): Result<Boolean> = runCatching {
        rest.isSuperAdminInitialized()
    }.recoverCatching { throw IllegalStateException(parseError(it)) }

    suspend fun adminFirstTimeSetup(email: String, password: String): Result<AuthResponseDto> = runCatching {
        val trimmedEmail = email.trim().lowercase()
        if (!android.util.Patterns.EMAIL_ADDRESS.matcher(trimmedEmail).matches() ||
            trimmedEmail.endsWith("@phone.hisabnexa.local")
        ) {
            throw IllegalStateException("Enter a valid admin email address.")
        }
        if (password.length < 8) {
            throw IllegalStateException("Admin password must be at least 8 characters.")
        }

        val alreadyInitialized = rest.isSuperAdminInitialized()
        if (alreadyInitialized) {
            throw IllegalStateException("Super Admin is already set up. Please sign in with your admin email and password.")
        }

        var body: AuthResponseDto? = null
        var retriedAfterDrop = false
        var lastErr: Throwable? = null

        // Preferred path: zero-email RPC bypasses Supabase Auth /signup confirmation emails
        val rpcAdminResult = runCatching {
            rest.adminSetupNoEmail(
                mapOf(
                    "p_email" to trimmedEmail,
                    "p_password" to password,
                    "p_full_name" to "Super Admin"
                )
            )
        }
        if (rpcAdminResult.isSuccess) {
            val loginResp = executeAuthWithRetry {
                client.anonAuthApi.signIn(AuthSignInRequest(email = trimmedEmail, password = password))
            }
            if (!loginResp.isSuccessful || loginResp.body()?.accessToken.isNullOrBlank()) {
                val errRaw = loginResp.errorBody()?.string().orEmpty()
                throw IllegalStateException(sanitizeServerErrorBody(errRaw, loginResp.code(), "Admin account created, but login failed."))
            }
            body = loginResp.body()
        } else {
            val rpcErr = rpcAdminResult.exceptionOrNull()!!
            if (!isMissingRpcError(rpcErr)) {
                throw IllegalStateException(parseError(rpcErr), rpcErr)
            }
        }

        if (body == null) {
            val signUpReq = AuthSignUpRequest(
                email = trimmedEmail,
                password = password,
                data = mapOf("full_name" to "Super Admin", "admin_setup" to "true")
            )
            for (attempt in 0 until 3) {
                try {
                    val resp = client.anonAuthApi.signUp(signUpReq)
                    if (!resp.isSuccessful) {
                        val errRaw = resp.errorBody()?.string().orEmpty()
                        val alreadyExists = errRaw.contains("already registered", ignoreCase = true) ||
                            errRaw.contains("already exists", ignoreCase = true)
                        if (alreadyExists && retriedAfterDrop) {
                            val loginResp = executeAuthWithRetry {
                                client.anonAuthApi.signIn(AuthSignInRequest(email = trimmedEmail, password = password))
                            }
                            if (loginResp.isSuccessful && !loginResp.body()?.accessToken.isNullOrBlank()) {
                                body = loginResp.body()
                                break
                            }
                        }
                        if (resp.code() in setOf(502, 503, 504, 520, 522, 524) && attempt < 2) {
                            retriedAfterDrop = true
                            client.resetAuthConnectionPool()
                            delay(if (attempt == 0) 450L else 950L)
                            continue
                        }
                        if (errRaw.contains("over_email_send_rate_limit", ignoreCase = true) ||
                            errRaw.contains("email rate limit exceeded", ignoreCase = true)
                        ) {
                            throw IllegalStateException(sanitizeServerErrorBody(errRaw, resp.code(), "Admin setup failed"))
                        }
                        val msg = runCatching { JSONObject(errRaw).optString("msg").ifBlank { JSONObject(errRaw).optString("message") } }.getOrNull()
                        throw IllegalStateException(msg?.takeIf { it.isNotBlank() } ?: sanitizeServerErrorBody(errRaw, resp.code(), "Admin setup failed"))
                    }
                    body = resp.body() ?: throw IllegalStateException("Empty auth response")
                    break
                } catch (e: Throwable) {
                    lastErr = e
                    if (!isConnectionOrPipeError(e) || attempt >= 2) {
                        throw e
                    }
                    retriedAfterDrop = true
                    client.resetAuthConnectionPool()
                    delay(if (attempt == 0) 450L else 950L)
                }
            }
        }

        var resolvedBody = body ?: throw (lastErr ?: IllegalStateException("Empty auth response"))
        if (resolvedBody.accessToken.isNullOrBlank()) {
            val loginResp = executeAuthWithRetry {
                client.anonAuthApi.signIn(AuthSignInRequest(email = trimmedEmail, password = password))
            }
            val loginBody = if (loginResp.isSuccessful) loginResp.body() else null
            if (loginBody?.accessToken != null) {
                resolvedBody = loginBody
            }
        }

        val token = resolvedBody.accessToken
            ?: throw IllegalStateException("Admin account created, but sign-in token was not returned. Ensure supabase/schema.sql is applied.")
        val uid = resolvedBody.user?.id ?: throw IllegalStateException("No admin user ID returned")
        prefs.saveSession(token, resolvedBody.refreshToken.orEmpty(), uid, "")

        val bootstrapResult = runCatching {
            rest.bootstrapSuperAdmin(mapOf("p_full_name" to "Super Admin", "p_mobile" to ""))
        }
        if (bootstrapResult.isFailure) {
            logout(revokeRemote = false)
            throw (bootstrapResult.exceptionOrNull() ?: IllegalStateException("Bootstrap super admin failed"))
        }

        val profile = rest.getProfiles(idFilter = "eq.$uid").firstOrNull()
        if (profile == null || profile.systemRole != "super_admin") {
            logout(revokeRemote = false)
            throw IllegalStateException("Unauthorized: Admin account verification failed.")
        }
        resolvedBody
    }.recoverCatching { throw IllegalStateException(parseError(it), it) }

    suspend fun adminSignIn(email: String, password: String): Result<ProfileDto> = runCatching {
        val trimmedEmail = email.trim().lowercase()
        if (!android.util.Patterns.EMAIL_ADDRESS.matcher(trimmedEmail).matches()) {
            throw IllegalStateException("Enter a valid admin email address.")
        }
        if (password.isBlank()) {
            throw IllegalStateException("Enter your admin password.")
        }

        val resp = executeAuthWithRetry {
            client.anonAuthApi.signIn(AuthSignInRequest(email = trimmedEmail, password = password))
        }
        if (!resp.isSuccessful) {
            if (resp.code() >= 500) {
                throw IllegalStateException("সার্ভার সাময়িকভাবে ব্যস্ত। অনুগ্রহ করে আবার চেষ্টা করুন। (${resp.code()})")
            }
            throw IllegalStateException("Invalid admin email or password.")
        }
        val body = resp.body() ?: throw IllegalStateException("Invalid login response")
        val token = body.accessToken ?: throw IllegalStateException("No session token returned")
        val uid = body.user?.id ?: throw IllegalStateException("No user ID returned")
        prefs.saveSession(token, body.refreshToken.orEmpty(), uid, "")

        val profileResult = runCatching { rest.getProfiles(idFilter = "eq.$uid").firstOrNull() }
        if (profileResult.isFailure) {
            logout(revokeRemote = false)
            throw (profileResult.exceptionOrNull() ?: IllegalStateException("Profile fetch failed"))
        }
        val profile = profileResult.getOrNull()
        if (profile == null || profile.systemRole != "super_admin" || profile.isSuspended) {
            logout(revokeRemote = false)
            throw IllegalStateException("Access denied: authorized Super Admin account required.")
        }
        profile
    }.recoverCatching { throw IllegalStateException(parseError(it), it) }

    suspend fun ensureProfileAndBusinessContext(
        expectedUserId: String = "",
        knownBusinessId: String = ""
    ): Result<Triple<ProfileDto, List<BusinessDto>, AppSettingsDto>> = runCatching {
        var session = prefs.current()
        val uid = expectedUserId.ifBlank { session.userId }
        val phone = session.phone
        if (uid.isBlank() || (session.accessToken.isBlank() && session.refreshToken.isBlank())) {
            throw IllegalStateException("Session expired. Please sign in.")
        }
        if (session.userId.isNotBlank() && session.userId != uid) {
            throw IllegalStateException("Session mismatch during account switch.")
        }
        val tokenSub = client.extractJwtUserId(session.accessToken)
        if (tokenSub.isNotBlank() && tokenSub != uid) {
            val refreshed = client.ensureValidAccessToken(forceRefresh = true)
            session = prefs.current()
            val refreshedSub = client.extractJwtUserId(session.accessToken)
            if (!refreshed || (refreshedSub.isNotBlank() && refreshedSub != uid)) {
                throw IllegalStateException("Session mismatch. Please sign in again.")
            }
        }
        if (session.accessToken.isBlank()) {
            val refreshed = client.ensureValidAccessToken(forceRefresh = true)
            session = prefs.current()
            if (!refreshed || session.accessToken.isBlank()) {
                throw IllegalStateException("Session expired. Please sign in.")
            }
        }

        var profiles = rest.getProfiles(idFilter = "eq.$uid")
        if (profiles.isEmpty()) {
            profiles = rest.upsertProfile(
                mapOf(
                    "id" to uid,
                    "full_name" to phone.ifBlank { "HisabNexa User" },
                    "mobile_number" to phone.ifBlank { null }
                )
            )
        }
        val profile = profiles.firstOrNull()
            ?: throw IllegalStateException("Profile not returned by server")

        // Verify the active session did not change mid-flight before reading businesses
        if (prefs.current().userId != uid) {
            throw IllegalStateException("Session mismatch during account switch.")
        }

        var businesses = rest.getBusinesses()
        if (businesses.isEmpty() && profile.systemRole != "super_admin") {
            // Defensive recovery: never mistake a temporary RLS/query miss for a brand-new account without a shop
            val recovered = linkedMapOf<String, BusinessDto>()
            runCatching { rest.getBusinessesByOwner("eq.$uid") }
                .getOrDefault(emptyList())
                .forEach { recovered[it.id] = it }

            val memberships = runCatching { rest.getMyMemberships("eq.$uid") }.getOrDefault(emptyList())
            memberships.map { it.businessId }.filter { it.isNotBlank() }.distinct().forEach { bId ->
                if (!recovered.containsKey(bId)) {
                    runCatching { rest.getBusinessById("eq.$bId") }
                        .getOrDefault(emptyList())
                        .forEach { recovered[it.id] = it }
                }
            }

            if (knownBusinessId.isNotBlank() && !recovered.containsKey(knownBusinessId)) {
                runCatching { rest.getBusinessById("eq.$knownBusinessId") }
                    .getOrDefault(emptyList())
                    .forEach { recovered[it.id] = it }
            }
            if (recovered.isNotEmpty()) {
                businesses = recovered.values.toList()
            }
        }

        val settings = runCatching { rest.getAppSettings().firstOrNull() }.getOrNull() ?: AppSettingsDto()
        Triple(profile, businesses.distinctBy { it.id }, settings)
    }.recoverCatching { throw IllegalStateException(parseError(it), it) }

    suspend fun registerBusiness(name: String, phone: String, address: String): Result<String> = runCatching {
        val res = rest.registerBusiness(mapOf("p_business_name" to name.trim(), "p_phone" to phone.trim(), "p_address" to address.trim()))
        val bizId = res["business_id"]?.toString().orEmpty()
        if (bizId.isNotBlank()) prefs.saveActiveBusiness(bizId)
        bizId
    }.recoverCatching { throw IllegalStateException(parseError(it), it) }

    suspend fun bootstrapSuperAdmin(fullName: String, mobile: String): Result<Unit> = runCatching {
        rest.bootstrapSuperAdmin(mapOf("p_full_name" to fullName.trim(), "p_mobile" to mobile.trim()))
        Unit
    }.recoverCatching { throw IllegalStateException(parseError(it), it) }

    suspend fun getMyMembership(businessId: String, userId: String): BusinessMemberDto? = runCatching {
        rest.getBusinessMembers("eq.$businessId").firstOrNull { it.userId == userId }
    }.getOrNull()

    suspend fun getDashboardSummary(businessId: String): Result<DashboardSummaryDto> = runCatching {
        rest.getDashboardSummary(mapOf("p_business_id" to businessId))
    }.recoverCatching { throw IllegalStateException(parseError(it), it) }

    suspend fun getCustomers(businessId: String): List<CustomerDto> =
        rest.getCustomers("eq.$businessId")

    suspend fun createCustomer(businessId: String, name: String, phone: String, address: String, openingDue: Double): Result<CustomerDto> = runCatching {
        rest.createCustomer(
            mapOf(
                "business_id" to businessId,
                "name" to name.trim(),
                "phone" to phone.trim(),
                "address" to address.trim(),
                "opening_balance" to openingDue,
                "current_due" to openingDue
            )
        ).firstOrNull() ?: throw IllegalStateException("Customer creation returned empty response")
    }.recoverCatching { throw IllegalStateException(parseError(it), it) }

    suspend fun updateCustomer(id: String, name: String, phone: String, address: String): Result<Unit> = runCatching {
        rest.updateCustomer("eq.$id", mapOf("name" to name.trim(), "phone" to phone.trim(), "address" to address.trim())).ensureSuccess()
        Unit
    }.recoverCatching { throw IllegalStateException(parseError(it), it) }

    suspend fun deleteCustomer(id: String): Result<Unit> = runCatching {
        rest.deleteCustomer("eq.$id").ensureSuccess()
        Unit
    }.recoverCatching { throw IllegalStateException(parseError(it), it) }

    suspend fun addCustomerDueAmount(
        businessId: String,
        customerId: String,
        addedAmount: Double,
        note: String = ""
    ): Result<Unit> = runCatching {
        val current = rest.getCustomers("eq.$businessId").firstOrNull { it.id == customerId }
            ?: throw IllegalStateException("Customer not found")
        val updatedDue = (current.currentDue + addedAmount).coerceAtLeast(0.0)
        val patch = mutableMapOf<String, Any?>("current_due" to updatedDue)
        if (note.isNotBlank()) {
            patch["notes"] = if (current.notes.isBlank()) note.trim() else "${current.notes}\n${note.trim()}"
        }
        rest.updateCustomer("eq.$customerId", patch).ensureSuccess()
        Unit
    }.recoverCatching { throw IllegalStateException(parseError(it), it) }

    suspend fun getCustomerLedgers(businessId: String, customerId: String): List<LedgerEntryDto> =
        rest.getCustomerLedgers("eq.$businessId", "eq.$customerId")

    suspend fun getSuppliers(businessId: String): List<SupplierDto> =
        rest.getSuppliers("eq.$businessId")

    suspend fun createSupplier(businessId: String, name: String, phone: String, company: String, address: String, openingDue: Double): Result<SupplierDto> = runCatching {
        rest.createSupplier(
            mapOf(
                "business_id" to businessId,
                "name" to name.trim(),
                "phone" to phone.trim(),
                "company_name" to company.trim(),
                "address" to address.trim(),
                "opening_balance" to openingDue,
                "current_due" to openingDue
            )
        ).firstOrNull() ?: throw IllegalStateException("Supplier creation returned empty response")
    }.recoverCatching { throw IllegalStateException(parseError(it), it) }

    suspend fun updateSupplier(id: String, name: String, phone: String, company: String, address: String): Result<Unit> = runCatching {
        rest.updateSupplier("eq.$id", mapOf("name" to name.trim(), "phone" to phone.trim(), "company_name" to company.trim(), "address" to address.trim())).ensureSuccess()
        Unit
    }.recoverCatching { throw IllegalStateException(parseError(it), it) }

    suspend fun deleteSupplier(id: String): Result<Unit> = runCatching {
        rest.deleteSupplier("eq.$id").ensureSuccess()
        Unit
    }.recoverCatching { throw IllegalStateException(parseError(it), it) }

    suspend fun getSupplierLedgers(businessId: String, supplierId: String): List<LedgerEntryDto> =
        rest.getSupplierLedgers("eq.$businessId", "eq.$supplierId")

    private val unsupportedVariantTables = ConcurrentHashMap.newKeySet<String>()
    private val candidateVariantTables = listOf(
        "product_variants",
        "product_colors",
        "color_stocks",
        "product_color_stocks",
        "product_color_stock",
        "color_stock",
        "stock_variants",
        "variant_stocks",
        "variants",
        "product_stocks",
        "product_options",
        "inventory_variants",
        "inventory_colors",
        "stock_entry_items",
        "product_imeis",
        "imei_records",
        "device_imeis",
        "product_units",
        "imei_list",
        "product_serials"
    )

    private data class RawProductExtraSpec(
        var color: String = "",
        val colorStock: LinkedHashMap<String, Int> = linkedMapOf(),
        val colorCanon: MutableMap<String, String> = mutableMapOf(),
        val colorImeis: LinkedHashMap<String, MutableList<String>> = linkedMapOf(),
        var ram: String = "",
        var rom: String = "",
        var brand: String = "",
        var model: String = "",
        var details: String = "",
        var fallbackStockQty: Double? = null,
        var hasChildStockRows: Boolean = false
    ) {
        fun hasAnyColorStock(): Boolean = colorStock.isNotEmpty()
        fun hasAnyImeis(): Boolean = colorImeis.values.any { it.isNotEmpty() }
        fun hasAnyData(): Boolean =
            color.isNotBlank() || colorStock.isNotEmpty() || hasAnyImeis() ||
                ram.isNotBlank() || rom.isNotBlank() || brand.isNotBlank() || model.isNotBlank()
    }

    private fun RawProductExtraSpec.addColorLabel(rawColor: String) {
        val cleaned = rawColor.trim()
        if (cleaned.isBlank() || cleaned.equals("null", true) || cleaned == "-") return
        color = ProductSpecUtils.mergeDistinctColors(color, cleaned)
    }

    private fun RawProductExtraSpec.addColorQty(rawColor: String, qty: Int, accumulate: Boolean) {
        val cleanColor = rawColor.trim()
        if (cleanColor.isBlank() || qty < 0) return
        if (!ProductSpecUtils.isPlausibleColorStockKey(cleanColor)) return
        val alias = ProductSpecUtils.canonicalColorAliasKey(cleanColor)
        val key = colorCanon.getOrPut(alias) { cleanColor }
        colorStock[key] = if (accumulate) (colorStock[key] ?: 0) + qty else qty
        addColorLabel(key)
    }

    private fun RawProductExtraSpec.addImei(rawColor: String, rawImei: String) {
        val cleanImei = rawImei.trim()
            .removePrefix("\"")
            .removeSuffix("\"")
            .trim()
        if (cleanImei.isBlank() || cleanImei.equals("null", true) || cleanImei == "-") return
        if (!cleanImei.any(Char::isDigit)) return
        val cleanColor = rawColor.trim().takeIf { it.isNotBlank() && !it.equals("null", true) && it != "-" }.orEmpty()
        val labelKey = if (cleanColor.isBlank()) {
            ""
        } else {
            val alias = ProductSpecUtils.canonicalColorAliasKey(cleanColor)
            colorCanon.getOrPut(alias) { cleanColor }.also { addColorLabel(it) }
        }
        val bucket = colorImeis.getOrPut(labelKey) { mutableListOf() }
        if (cleanImei !in bucket) bucket.add(cleanImei)
    }

    private fun RawProductExtraSpec.mergeColorImeisFromEncoded(encodedImei: String, fallbackColor: String = "") {
        if (encodedImei.isBlank()) return
        val parsed = ProductSpecUtils.parseColorImeis(encodedImei)
        if (parsed.isEmpty()) {
            encodedImei.split(Regex("[,;|/\\n\\s]+")).forEach { addImei(fallbackColor, it) }
            return
        }
        val displayLabels = mutableMapOf<String, String>()
        if (!encodedImei.trim().startsWith("{") && !encodedImei.trim().startsWith("[")) {
            encodedImei.split(Regex("[,;|\\n]+")).forEach { tok ->
                val idx = tok.indexOf(':')
                if (idx > 0) {
                    val lbl = tok.substring(0, idx).trim()
                    if (ProductSpecUtils.isKnownColorToken(lbl)) {
                        displayLabels.putIfAbsent(ProductSpecUtils.canonicalColorAliasKey(lbl), lbl)
                    }
                }
            }
        }
        parsed.forEach { (canonKey, list) ->
            val label = if (canonKey.isBlank()) fallbackColor else displayLabels[canonKey] ?: canonKey.replaceFirstChar { it.uppercase() }
            list.forEach { addImei(label, it) }
        }
    }

    private fun RawProductExtraSpec.mergeFrom(
        other: RawProductExtraSpec,
        preferOtherColorStock: Boolean = false
    ) {
        if (brand.isBlank() && other.brand.isNotBlank()) brand = other.brand
        if (model.isBlank() && other.model.isNotBlank()) model = other.model
        if (ram.isBlank() && other.ram.isNotBlank()) ram = other.ram
        if (rom.isBlank() && other.rom.isNotBlank()) rom = other.rom
        if (details.isBlank() && other.details.isNotBlank()) details = other.details
        if (other.color.isNotBlank()) addColorLabel(other.color)
        if (other.fallbackStockQty != null && (fallbackStockQty == null || fallbackStockQty == 0.0)) {
            fallbackStockQty = other.fallbackStockQty
        }
        if (other.hasChildStockRows) hasChildStockRows = true
        if (other.colorStock.isNotEmpty()) {
            if (preferOtherColorStock || colorStock.isEmpty()) {
                other.colorStock.forEach { (c, q) ->
                    val alias = ProductSpecUtils.canonicalColorAliasKey(c)
                    val existing = colorStock.keys.firstOrNull { ProductSpecUtils.canonicalColorAliasKey(it) == alias }
                    if (existing == null || preferOtherColorStock) {
                        if (existing != null) colorStock.remove(existing)
                        val key = colorCanon.getOrPut(alias) { c }
                        colorStock[key] = q
                        addColorLabel(key)
                    }
                }
            } else {
                other.colorStock.forEach { (c, q) ->
                    val alias = ProductSpecUtils.canonicalColorAliasKey(c)
                    if (colorStock.keys.none { ProductSpecUtils.canonicalColorAliasKey(it) == alias }) {
                        val key = colorCanon.getOrPut(alias) { c }
                        colorStock[key] = q
                        addColorLabel(key)
                    }
                }
            }
        }
        other.colorImeis.forEach { (c, list) ->
            list.forEach { im -> addImei(c, im) }
        }
    }

    private fun RawProductExtraSpec.toEncodedDescription(): String {
        val imeiStr = ProductSpecUtils.encodeColorImeisMap(colorImeis)
        return ProductSpecUtils.encodeDescription(
            brand = brand,
            model = model,
            color = color,
            ram = ram,
            rom = rom,
            details = details,
            date = "",
            imei = imeiStr,
            colorStock = colorStock,
            includeRamRom = ram.isNotBlank() || rom.isNotBlank()
        )
    }

    private fun mergeInventoryIntoProducts(
        products: List<ProductDto>,
        inventoryRows: List<InventoryRowDto>
    ): List<ProductDto> {
        if (inventoryRows.isEmpty()) return products
        val invByProductId = inventoryRows.associateBy { it.productId }
        return products.map { prod ->
            val inv = invByProductId[prod.id] ?: return@map prod
            val invMs = DateUtils.parseIsoMillis(inv.updatedAt)
            val prodMs = DateUtils.parseIsoMillis(prod.updatedAt)
            val mergedDesc = if (inv.colorStockNote.isNotBlank()) {
                ProductSpecUtils.mergeDescriptionSpecs(
                    primaryDesc = prod.description,
                    fallbackDesc = inv.colorStockNote
                )
            } else {
                prod.description
            }
            val qtyChanged = invMs > prodMs && inv.quantityOnHand != prod.stockQuantity
            when {
                qtyChanged -> prod.copy(
                    stockQuantity = inv.quantityOnHand,
                    updatedAt = inv.updatedAt ?: prod.updatedAt,
                    description = mergedDesc
                )
                mergedDesc != prod.description -> prod.copy(description = mergedDesc)
                else -> prod
            }
        }
    }

    private suspend fun fetchProductsDirectWithInventory(businessId: String): List<ProductDto> {
        val rawProducts = rest.getProducts("eq.$businessId")
        val invRows = runCatching { rest.getInventory("eq.$businessId") }
            .onFailure { Log.w("HisabNexaSync", "inventory fallback fetch failed: ${it.message}") }
            .getOrDefault(emptyList())
        return enrichProductSpecsFromTable(businessId, mergeInventoryIntoProducts(rawProducts, invRows))
    }

    suspend fun getProductsSecure(businessId: String): List<ProductDto> =
        getProductsSecureRaw(businessId)
            .filterNot { it.sku == SYSTEM_MANUAL_SALE_SKU || it.status.equals("inactive", ignoreCase = true) }

    private fun extractImeiValuesFromJsonValue(rawVal: Any?): List<String> {
        if (rawVal == null || rawVal == JSONObject.NULL) return emptyList()
        return when (rawVal) {
            is JSONArray -> buildList {
                for (i in 0 until rawVal.length()) {
                    val item = rawVal.opt(i) ?: continue
                    if (item is JSONObject) {
                        extractImeiValuesFromJsonValue(item).forEach { add(it) }
                    } else {
                        val s = item.toString().trim()
                        if (s.isNotBlank() && !s.equals("null", true) && s.any(Char::isDigit)) add(s)
                    }
                }
            }
            is JSONObject -> buildList {
                val keys = rawVal.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = rawVal.opt(k)
                    extractImeiValuesFromJsonValue(v).forEach { add(it) }
                }
            }
            is Number -> listOf(rawVal.toString())
            is String -> {
                val trimmed = rawVal.trim()
                if (trimmed.isBlank() || trimmed.equals("null", true)) return emptyList()
                trimmed.split(Regex("[,;|/\\n\\s]+"))
                    .map { it.trim() }
                    .filter { it.isNotBlank() && !it.equals("null", true) && it.any(Char::isDigit) }
            }
            else -> emptyList()
        }
    }

    private fun extractExtraSpecFromRawJsonRows(
        rows: JSONArray,
        targetProductIds: Set<String>,
        idKeys: List<String> = listOf("product_id", "prod_id", "item_id"),
        isChildRowTable: Boolean = true
    ): Map<String, RawProductExtraSpec> {
        val result = mutableMapOf<String, RawProductExtraSpec>()
        val strictColorKeys = listOf(
            "color", "colour", "color_name", "colour_name", "color_names", "variant_color",
            "product_color", "product_colors", "available_colors", "available_color",
            "color_list", "colour_list", "color_label", "color_options", "selected_color",
            "chosen_color", "primary_color", "device_color", "body_color", "stock_color",
            "stock_colors", "phone_color", "item_color", "unit_color",
            "shade", "swatch", "finish", "colors", "colours"
        )
        val nonProductColorUiTokens = listOf(
            "bg_", "background", "theme", "accent", "border", "text_", "font", "badge",
            "button", "btn", "icon", "card", "header", "footer", "hex", "rgb", "hsl",
            "css", "ui_", "brand_color", "status_color", "label_color", "tag_color",
            "highlight", "tint", "gradient", "shadow", "color_code"
        )
        val fallbackLabelKeys = listOf("label", "name", "variant_name")
        val qtyKeys = listOf(
            "stock_quantity", "quantity", "quantity_on_hand", "stock", "qty", "available_qty",
            "available", "count", "pieces", "pcs", "stock_qty", "remaining_qty", "remaining_stock",
            "current_stock", "in_stock", "qty_on_hand", "on_hand", "balance", "units", "total_qty"
        )
        val imeiKeys = listOf(
            "imei", "emei", "imei_number", "imei_numbers", "imeis", "imei_list",
            "imei_1", "imei_2", "imei1", "imei2", "serial", "serial_number",
            "serial_numbers", "serials", "color_imeis", "colorImeis", "color_imei"
        )
        val nestedKeys = listOf(
            "color_stock", "colorStock", "color_stocks", "colour_stock", "stock_by_color",
            "variants", "product_variants", "color_variants", "variants_json", "options",
            "metadata", "attributes", "specs", "specifications", "stock_details", "stock_info",
            "stock_data", "extra", "extra_info", "meta", "data", "custom_fields", "product_details",
            "product_colors", "color_options", "stock_variants"
        )
        val soldStatuses = setOf("sold", "returned", "deleted", "inactive", "damaged")

        fun isDynamicColorKey(rawKey: String): Boolean {
            val low = rawKey.trim().lowercase()
            if (low.isBlank() || nonProductColorUiTokens.any { low.contains(it) }) return false
            if (low.contains("stock") || low.contains("qty") || low.contains("quant") || low.contains("count")) return false
            return low.contains("color") || low.contains("colour") || low.contains("shade") ||
                low.contains("swatch") || low.contains("finish") || low.contains("কালার") ||
                low == "রঙ" || low == "রং"
        }

        fun extractArrayColorTokens(arr: JSONArray): String {
            var acc = ""
            for (idx in 0 until arr.length()) {
                when (val item = arr.opt(idx)) {
                    is JSONObject -> {
                        val c = strictColorKeys.firstNotNullOfOrNull { k2 ->
                            item.optString(k2).trim().takeIf { it.isNotBlank() && !it.equals("null", true) }
                        } ?: item.optString("name").trim().takeIf {
                            it.isNotBlank() && !it.equals("null", true) && ProductSpecUtils.isPlausibleColorStockKey(it)
                        }
                        if (!c.isNullOrBlank()) acc = ProductSpecUtils.mergeDistinctColors(acc, c)
                    }
                    is String -> {
                        val sv = item.trim()
                        if (sv.isNotBlank() && !sv.equals("null", true) && !sv.matches(Regex("^#[0-9a-fA-F]{3,8}$"))) {
                            acc = ProductSpecUtils.mergeDistinctColors(acc, sv)
                        }
                    }
                }
            }
            return acc
        }

        fun scanNestedColorAndStock(
            obj: JSONObject,
            extra: RawProductExtraSpec,
            singleRowColor: String,
            isSoldOut: Boolean,
            depth: Int,
            onFoundStock: () -> Unit,
            onFoundImei: () -> Unit
        ) {
            if (depth > 2) return
            nestedKeys.forEach { nk ->
                val rawNested = obj.opt(nk) ?: return@forEach
                val nestedStr = rawNested.toString().trim()
                if (nestedStr.isBlank() || nestedStr.equals("null", true)) return@forEach
                if (nestedStr.startsWith("{") || nestedStr.startsWith("[")) {
                    val nestedStock = ProductSpecUtils.parseColorStock(nestedStr)
                    if (nestedStock.isNotEmpty() && !isSoldOut) {
                        nestedStock.forEach { (c, q) ->
                            extra.addColorQty(c, q, accumulate = isChildRowTable)
                            if (isChildRowTable) extra.hasChildStockRows = true
                        }
                        onFoundStock()
                    }
                    if (nestedStr.startsWith("{")) {
                        val parsedObjSpec = ProductSpecUtils.parseSpec(nestedStr)
                        if (parsedObjSpec.color.isNotBlank()) extra.addColorLabel(parsedObjSpec.color)
                        if (parsedObjSpec.brand.isNotBlank() && extra.brand.isBlank()) extra.brand = parsedObjSpec.brand
                        if (parsedObjSpec.model.isNotBlank() && extra.model.isBlank()) extra.model = parsedObjSpec.model
                        if (parsedObjSpec.ram.isNotBlank() && extra.ram.isBlank()) extra.ram = parsedObjSpec.ram
                        if (parsedObjSpec.rom.isNotBlank() && extra.rom.isBlank()) extra.rom = parsedObjSpec.rom
                        if (parsedObjSpec.imei.isNotBlank() && !isSoldOut) {
                            extra.mergeColorImeisFromEncoded(parsedObjSpec.imei, fallbackColor = singleRowColor)
                            onFoundImei()
                        }
                        runCatching { JSONObject(nestedStr) }.getOrNull()?.let { subObj ->
                            scanNestedColorAndStock(subObj, extra, singleRowColor, isSoldOut, depth + 1, onFoundStock, onFoundImei)
                        }
                    } else if (nestedStr.startsWith("[")) {
                        val arr = runCatching { JSONArray(nestedStr) }.getOrNull()
                        if (arr != null) {
                            for (j in 0 until arr.length()) {
                                when (val elem = arr.opt(j)) {
                                    is JSONObject -> {
                                        val itemColor = strictColorKeys.asSequence()
                                            .map { elem.optString(it).trim() }
                                            .firstOrNull { it.isNotBlank() && !it.equals("null", true) }
                                            .orEmpty()
                                            .ifBlank { singleRowColor }
                                        if (itemColor.isNotBlank()) extra.addColorLabel(itemColor)
                                        if (!isSoldOut) {
                                            imeiKeys.forEach { ik ->
                                                val iv = elem.opt(ik) ?: return@forEach
                                                val s = iv.toString().trim()
                                                if (s.isNotBlank() && !s.equals("null", true)) {
                                                    extractImeiValuesFromJsonValue(iv).forEach { im -> extra.addImei(itemColor, im) }
                                                    onFoundImei()
                                                }
                                            }
                                        }
                                    }
                                    is String -> {
                                        val sv = elem.trim()
                                        if (sv.isNotBlank() && !sv.equals("null", true) &&
                                            (nk.contains("color", true) || nk.contains("colour", true) || ProductSpecUtils.isKnownColorToken(sv))
                                        ) {
                                            val mapFromStr = ProductSpecUtils.parseColorStock(sv)
                                            if (mapFromStr.isNotEmpty() && !isSoldOut) {
                                                mapFromStr.forEach { (c, q) ->
                                                    extra.addColorQty(c, q, accumulate = isChildRowTable)
                                                    if (isChildRowTable) extra.hasChildStockRows = true
                                                }
                                                onFoundStock()
                                            } else if (ProductSpecUtils.isPlausibleColorStockKey(sv)) {
                                                extra.addColorLabel(sv)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: continue
            val pid = idKeys.asSequence()
                .map { row.optString(it).trim() }
                .firstOrNull { it.isNotBlank() && !it.equals("null", true) }
                .orEmpty()
            if (pid.isBlank() || (targetProductIds.isNotEmpty() && pid !in targetProductIds)) continue

            val statusLow = row.optString("status").trim().lowercase()
            val isSoldOut = isChildRowTable && (
                row.optBoolean("is_sold", false) ||
                    row.optBoolean("sold", false) ||
                    row.optBoolean("is_deleted", false) ||
                    statusLow in soldStatuses
                )

            val extra = result.getOrPut(pid) { RawProductExtraSpec() }

            // 1. Direct color string(s) on this row (including custom dynamic color columns)
            var rawColorMerged = ""
            strictColorKeys.forEach { ck ->
                val v = row.opt(ck) ?: return@forEach
                val extracted = when (v) {
                    is JSONArray -> extractArrayColorTokens(v)
                    is JSONObject -> ""
                    is String -> {
                        val s = v.trim()
                        when {
                            s.isBlank() || s.equals("null", true) || s.matches(Regex("^#[0-9a-fA-F]{3,8}$")) -> ""
                            s.startsWith("[") && s.endsWith("]") -> runCatching { JSONArray(s) }.getOrNull()?.let { extractArrayColorTokens(it) }.orEmpty()
                            else -> s
                        }
                    }
                    else -> ""
                }
                if (extracted.isNotBlank()) {
                    rawColorMerged = ProductSpecUtils.mergeDistinctColors(rawColorMerged, extracted)
                }
            }
            val rowKeysIter = row.keys()
            while (rowKeysIter.hasNext()) {
                val rk = rowKeysIter.next()
                if (rk !in strictColorKeys && isDynamicColorKey(rk)) {
                    val v = row.opt(rk) ?: continue
                    val rawStr = when (v) {
                        is JSONArray -> extractArrayColorTokens(v)
                        is String -> v.trim().takeIf { it.isNotBlank() && !it.equals("null", true) && !it.matches(Regex("^#[0-9a-fA-F]{3,8}$")) }.orEmpty()
                        else -> ""
                    }
                    if (rawStr.isNotBlank()) {
                        val validTokens = rawStr.split(Regex("[,;/•+&\\n]|\\band\\b|\\bএবং\\b", RegexOption.IGNORE_CASE))
                            .map { it.trim() }
                            .filter { it.isNotBlank() && ProductSpecUtils.isPlausibleColorStockKey(it) }
                        if (validTokens.isNotEmpty()) {
                            rawColorMerged = ProductSpecUtils.mergeDistinctColors(rawColorMerged, validTokens.joinToString(", "))
                        }
                    }
                }
            }
            val rawColorFromCols: String? = rawColorMerged.takeIf { it.isNotBlank() }
                ?: if (isChildRowTable) {
                    fallbackLabelKeys.asSequence()
                        .map { row.optString(it).trim() }
                        .firstOrNull { it.isNotBlank() && !it.equals("null", true) && ProductSpecUtils.isKnownColorToken(it) }
                } else null

            // 2. Structured text columns (description, hn_color_stock_note, note, notes, variant, product_name, details, specs)
            val textBundle = listOf(
                row.optString("hn_color_stock_note"),
                row.optString("description"),
                row.optString("note"),
                row.optString("notes"),
                row.optString("variant"),
                row.optString("details"),
                row.optString("spec"),
                row.optString("specifications"),
                if (isChildRowTable) row.optString("product_name") else ""
            ).filter { it.isNotBlank() && !it.equals("null", true) }.joinToString(" | ")
            val parsedText = if (textBundle.isNotBlank()) ProductSpecUtils.parseSpec(textBundle) else ProductSpecMeta()

            if (extra.brand.isBlank()) {
                val b = row.optString("brand").trim().takeIf { it.isNotBlank() && !it.equals("null", true) }
                    ?: parsedText.brand
                if (b.isNotBlank()) extra.brand = b
            }
            if (extra.model.isBlank()) {
                val m = row.optString("model").trim().takeIf { it.isNotBlank() && !it.equals("null", true) }
                    ?: parsedText.model
                if (m.isNotBlank()) extra.model = m
            }
            if (extra.ram.isBlank()) {
                val r = listOf("ram", "ram_gb", "memory").asSequence()
                    .map { row.optString(it).trim() }
                    .firstOrNull { it.isNotBlank() && !it.equals("null", true) }
                    ?.let { ProductSpecUtils.formatMemoryGb(it) }
                    ?: parsedText.ram
                if (r.isNotBlank()) extra.ram = r
            }
            if (extra.rom.isBlank()) {
                val s = listOf("rom", "rom_gb", "storage", "internal_storage").asSequence()
                    .map { row.optString(it).trim() }
                    .firstOrNull { it.isNotBlank() && !it.equals("null", true) }
                    ?.let { ProductSpecUtils.formatMemoryGb(it) }
                    ?: parsedText.rom
                if (s.isNotBlank()) extra.rom = s
            }

            if (rawColorFromCols != null) {
                val colStockFromCol = ProductSpecUtils.parseColorStock(rawColorFromCols)
                if (colStockFromCol.isNotEmpty() && !isSoldOut) {
                    colStockFromCol.forEach { (c, q) ->
                        extra.addColorQty(c, q, accumulate = isChildRowTable)
                        if (isChildRowTable) extra.hasChildStockRows = true
                    }
                } else {
                    extra.addColorLabel(rawColorFromCols)
                }
            }
            if (parsedText.color.isNotBlank()) {
                extra.addColorLabel(parsedText.color)
            }

            val resolvedRowColor = rawColorFromCols.orEmpty().ifBlank { parsedText.color }
            val singleColors = resolvedRowColor
                .split(Regex("[,;/•+&\\n]|\\band\\b|\\bএবং\\b", RegexOption.IGNORE_CASE))
                .map { it.trim() }
                .filter { it.isNotBlank() && it != "-" }
                .distinctBy { ProductSpecUtils.canonicalColorAliasKey(it) }
            val singleRowColor = if (singleColors.size == 1) singleColors.first() else ""

            if (parsedText.colorStock.isNotEmpty() && !isSoldOut) {
                parsedText.colorStock.forEach { (c, q) ->
                    extra.addColorQty(c, q, accumulate = isChildRowTable)
                    if (isChildRowTable) extra.hasChildStockRows = true
                }
            }
            if (parsedText.imei.isNotBlank() && !isSoldOut) {
                extra.mergeColorImeisFromEncoded(parsedText.imei, fallbackColor = singleRowColor)
            }

            // 3. Direct IMEI / serial columns on this row
            var foundRowImei = false
            if (!isSoldOut) {
                imeiKeys.forEach { ik ->
                    val rawVal = row.opt(ik) ?: return@forEach
                    val rawStr = rawVal.toString().trim()
                    if (rawStr.isBlank() || rawStr.equals("null", true)) return@forEach
                    when {
                        rawVal is JSONObject || rawVal is JSONArray -> {
                            extra.mergeColorImeisFromEncoded(rawStr, fallbackColor = singleRowColor)
                            foundRowImei = true
                        }
                        rawStr.startsWith("{") || rawStr.startsWith("[") || rawStr.contains(":") -> {
                            extra.mergeColorImeisFromEncoded(rawStr, fallbackColor = singleRowColor)
                            foundRowImei = true
                        }
                        else -> {
                            val vals = extractImeiValuesFromJsonValue(rawVal)
                            vals.forEach { v -> extra.addImei(singleRowColor, v) }
                            if (vals.isNotEmpty()) foundRowImei = true
                        }
                    }
                }
            }

            // 4. Nested JSON containers (recursive up to depth 2, supporting object & string arrays)
            var foundNestedStock = false
            scanNestedColorAndStock(
                obj = row,
                extra = extra,
                singleRowColor = singleRowColor,
                isSoldOut = isSoldOut,
                depth = 0,
                onFoundStock = { foundNestedStock = true },
                onFoundImei = { foundRowImei = true }
            )

            // 5. Row-level quantity fallback
            val qtyValue = qtyKeys.asSequence()
                .mapNotNull { k ->
                    val v = row.opt(k)
                    when (v) {
                        is Number -> v.toDouble()
                        is String -> v.trim().toDoubleOrNull()
                        else -> null
                    }
                }
                .firstOrNull()
            if (!isChildRowTable && qtyValue != null && qtyValue > 0.0) {
                if (extra.fallbackStockQty == null || qtyValue > (extra.fallbackStockQty ?: 0.0)) {
                    extra.fallbackStockQty = qtyValue
                }
            }
            if (isChildRowTable && !foundNestedStock && parsedText.colorStock.isEmpty() && singleRowColor.isNotBlank() && !isSoldOut) {
                when {
                    qtyValue != null && qtyValue >= 0.0 -> {
                        extra.addColorQty(singleRowColor, qtyValue.toInt(), accumulate = true)
                        extra.hasChildStockRows = true
                    }
                    qtyValue == null && foundRowImei -> {
                        extra.addColorQty(singleRowColor, 1, accumulate = true)
                        extra.hasChildStockRows = true
                    }
                }
            }
        }
        return result
    }

    private suspend fun fetchRawTableJson(url: String, tableCacheKey: String? = null): JSONArray? {
        if (tableCacheKey != null && tableCacheKey in unsupportedVariantTables) return null
        return runCatching {
            val resp = rest.getRawTableRows(url)
            if (resp.code() == 404) {
                if (tableCacheKey != null) unsupportedVariantTables.add(tableCacheKey)
                return null
            }
            if (!resp.isSuccessful) {
                val err = resp.errorBody()?.string().orEmpty()
                if (err.contains("PGRST205") || err.contains("does not exist", true)) {
                    if (tableCacheKey != null) unsupportedVariantTables.add(tableCacheKey)
                }
                return null
            }
            val raw = resp.body()?.string().orEmpty().trim()
            if (raw.startsWith("[")) JSONArray(raw) else null
        }.getOrNull()
    }

    private suspend fun fetchExtraColorAndImeiByProduct(
        businessId: String,
        targetProductIds: Set<String>,
        productById: Map<String, ProductDto>,
        alreadyHaveColorStock: Set<String>,
        alreadyHaveImei: Set<String>,
        includeMovementFallback: Boolean = true
    ): Map<String, RawProductExtraSpec> {
        if (targetProductIds.isEmpty() || !SupabaseConfig.isConfigured) return emptyMap()
        val combined = mutableMapOf<String, RawProductExtraSpec>()
        val baseUrl = SupabaseConfig.url.trimEnd('/')

        fun mergeMap(incoming: Map<String, RawProductExtraSpec>, preferColorStock: Boolean = false) {
            incoming.forEach { (pid, extra) ->
                if (!extra.hasAnyData()) return@forEach
                val dst = combined.getOrPut(pid) { RawProductExtraSpec() }
                dst.mergeFrom(extra, preferOtherColorStock = preferColorStock)
            }
        }

        // 1. Check optional child variant / IMEI tables (most authoritative for per-color stock & IMEIs)
        for (table in candidateVariantTables) {
            if (table in unsupportedVariantTables) continue
            val needColorStock = targetProductIds.filterNot {
                it in alreadyHaveColorStock || combined[it]?.hasAnyColorStock() == true
            }
            val needImei = targetProductIds.filterNot {
                it in alreadyHaveImei || combined[it]?.hasAnyImeis() == true
            }
            val activeNeed = (needColorStock + needImei).toSet()
            if (activeNeed.isEmpty()) break

            runCatching {
                val url = "$baseUrl/rest/v1/$table?business_id=eq.$businessId&limit=1000"
                val resp = rest.getRawTableRows(url)
                if (resp.code() == 404) {
                    unsupportedVariantTables.add(table)
                    return@runCatching
                }
                val finalRaw = if (!resp.isSuccessful) {
                    val err = resp.errorBody()?.string().orEmpty()
                    if (err.contains("PGRST205") || err.contains("does not exist", true)) {
                        unsupportedVariantTables.add(table)
                        return@runCatching
                    }
                    if (err.contains("business_id", true)) {
                        val idsChunk = activeNeed.take(30).joinToString(",")
                        val fallbackUrl = "$baseUrl/rest/v1/$table?product_id=in.($idsChunk)&limit=1000"
                        val fbResp = rest.getRawTableRows(fallbackUrl)
                        if (fbResp.isSuccessful) fbResp.body()?.string().orEmpty().trim()
                        else {
                            if (fbResp.code() == 404) unsupportedVariantTables.add(table)
                            ""
                        }
                    } else ""
                } else {
                    resp.body()?.string().orEmpty().trim()
                }
                if (finalRaw.startsWith("[")) {
                    val parsed = extractExtraSpecFromRawJsonRows(
                        rows = JSONArray(finalRaw),
                        targetProductIds = targetProductIds,
                        idKeys = listOf("product_id", "prod_id", "item_id"),
                        isChildRowTable = true
                    )
                    if (parsed.isNotEmpty()) {
                        mergeMap(parsed, preferColorStock = false)
                        Log.d("HisabNexaColorSync", "Resolved color/stock/IMEI from $table for ${parsed.size} products")
                    }
                }
            }
        }

        // 2. Check product-scoped stock_movements (both raw JSON extra columns AND typed notes)
        if (includeMovementFallback) {
            val missingAfterVariants = targetProductIds.filterNot {
                (it in alreadyHaveColorStock || combined[it]?.hasAnyColorStock() == true) &&
                    (it in alreadyHaveImei || combined[it]?.hasAnyImeis() == true)
            }.toSet()
            if (missingAfterVariants.isNotEmpty()) {
                runCatching {
                    val allMoves = mutableListOf<StockMovementDto>()
                    missingAfterVariants.toList().chunked(25).forEach { chunk ->
                        val inFilter = "in.(${chunk.joinToString(",")})"
                        val mvUrl = "$baseUrl/rest/v1/stock_movements?business_id=eq.$businessId&product_id=$inFilter&order=created_at.asc&limit=1000"
                        val mvRawArr = fetchRawTableJson(mvUrl)
                        if (mvRawArr != null) {
                            val fromRawMv = extractExtraSpecFromRawJsonRows(
                                rows = mvRawArr,
                                targetProductIds = chunk.toSet(),
                                idKeys = listOf("product_id"),
                                isChildRowTable = true
                            )
                            fromRawMv.forEach { (pid, extra) ->
                                // Only take IMEIs/colors/labels from raw movement JSON; let chronological logic compute net qty
                                val labelOnly = RawProductExtraSpec(
                                    color = extra.color,
                                    colorImeis = extra.colorImeis,
                                    ram = extra.ram,
                                    rom = extra.rom,
                                    brand = extra.brand,
                                    model = extra.model
                                )
                                if (labelOnly.hasAnyData()) {
                                    combined.getOrPut(pid) { RawProductExtraSpec() }.mergeFrom(labelOnly)
                                }
                            }
                        }
                        runCatching {
                            allMoves.addAll(rest.getStockMovementsByProductIds("eq.$businessId", inFilter))
                        }
                    }
                    if (allMoves.isNotEmpty()) {
                        val movesByProd = allMoves.groupBy { it.productId }
                        var resolvedCount = 0
                        missingAfterVariants.forEach { pid ->
                            if (pid in alreadyHaveColorStock || combined[pid]?.hasAnyColorStock() == true) return@forEach
                            val prod = productById[pid] ?: return@forEach
                            val pMoves = movesByProd[pid].orEmpty()
                            if (pMoves.isEmpty()) return@forEach
                            val emptySpec = ProductSpecUtils.parseProductSpec(prod).copy(colorStock = emptyMap())
                            val derived = ProductSpecUtils.resolveColorStockForProduct(
                                product = prod,
                                spec = emptySpec,
                                movements = pMoves,
                                vouchers = emptyList()
                            )
                            val distinctColorCount = emptySpec.color
                                .split(Regex("[,;/•+&]|\\band\\b|\\bএবং\\b", RegexOption.IGNORE_CASE))
                                .count { it.trim().isNotBlank() && it.trim() != "-" }
                            if (derived.isNotEmpty() && (derived.size > 1 || distinctColorCount != 1)) {
                                val mvExtra = RawProductExtraSpec()
                                derived.forEach { (c, q) -> mvExtra.addColorQty(c, q, accumulate = false) }
                                combined.getOrPut(pid) { RawProductExtraSpec() }.mergeFrom(mvExtra)
                                resolvedCount++
                            }
                        }
                        if (resolvedCount > 0) {
                            Log.d("HisabNexaColorSync", "Resolved color stock from scoped stock_movements for $resolvedCount products")
                        }
                    }
                }
            }
        }

        // 3. Check purchase_items minus sold sale_items (per-color qty & unsold IMEIs)
        val missingAfterMoves = targetProductIds.filterNot {
            (it in alreadyHaveColorStock || combined[it]?.hasAnyColorStock() == true) &&
                (it in alreadyHaveImei || combined[it]?.hasAnyImeis() == true)
        }.toSet()
        if (missingAfterMoves.isNotEmpty() && "purchase_items" !in unsupportedVariantTables) {
            runCatching {
                val resp = rest.getPurchaseItemsRaw("eq.$businessId")
                if (resp.code() == 404) {
                    unsupportedVariantTables.add("purchase_items")
                } else if (resp.isSuccessful) {
                    val raw = resp.body()?.string().orEmpty().trim()
                    if (raw.startsWith("[")) {
                        val purchased = extractExtraSpecFromRawJsonRows(
                            rows = JSONArray(raw),
                            targetProductIds = missingAfterMoves,
                            idKeys = listOf("product_id", "prod_id", "item_id"),
                            isChildRowTable = true
                        )
                        if (purchased.isNotEmpty()) {
                            val soldByProduct = mutableMapOf<String, RawProductExtraSpec>()
                            purchased.keys.toList().chunked(25).forEach { chunk ->
                                runCatching {
                                    val inFilter = "in.(${chunk.joinToString(",")})"
                                    val sResp = rest.getSaleItemsByProductIdsRaw("eq.$businessId", inFilter)
                                    if (sResp.isSuccessful) {
                                        val sRaw = sResp.body()?.string().orEmpty().trim()
                                        if (sRaw.startsWith("[")) {
                                            soldByProduct.putAll(
                                                extractExtraSpecFromRawJsonRows(
                                                    rows = JSONArray(sRaw),
                                                    targetProductIds = chunk.toSet(),
                                                    idKeys = listOf("product_id", "prod_id", "item_id"),
                                                    isChildRowTable = true
                                                )
                                            )
                                        }
                                    }
                                }
                            }
                            purchased.forEach { (pid, pExtra) ->
                                val sExtra = soldByProduct[pid]
                                val netExtra = RawProductExtraSpec(
                                    color = pExtra.color,
                                    ram = pExtra.ram,
                                    rom = pExtra.rom,
                                    brand = pExtra.brand,
                                    model = pExtra.model
                                )
                                if (pExtra.colorStock.isNotEmpty() && pid !in alreadyHaveColorStock && combined[pid]?.hasAnyColorStock() != true) {
                                    pExtra.colorStock.forEach { (color, boughtQty) ->
                                        val soldQty = ProductSpecUtils.findColorStockQty(color, sExtra?.colorStock.orEmpty()) ?: 0
                                        netExtra.addColorQty(color, (boughtQty - soldQty).coerceAtLeast(0), accumulate = false)
                                    }
                                    netExtra.hasChildStockRows = true
                                }
                                if (pExtra.hasAnyImeis()) {
                                    val soldImeis = sExtra?.colorImeis?.values?.flatten()?.map { it.trim() }?.toSet().orEmpty()
                                    pExtra.colorImeis.forEach { (c, list) ->
                                        list.filterNot { it.trim() in soldImeis }.forEach { im -> netExtra.addImei(c, im) }
                                    }
                                }
                                if (netExtra.hasAnyData()) {
                                    combined.getOrPut(pid) { RawProductExtraSpec() }.mergeFrom(netExtra)
                                }
                            }
                            Log.d("HisabNexaColorSync", "Resolved color/stock/IMEI from purchase_items for ${purchased.size} products")
                        }
                    }
                } else {
                    val err = resp.errorBody()?.string().orEmpty()
                    if (err.contains("PGRST205") || err.contains("does not exist", true)) {
                        unsupportedVariantTables.add("purchase_items")
                    }
                }
            }
        }

        return combined
    }

    private suspend fun enrichProductSpecsFromTable(
        businessId: String,
        secureProducts: List<ProductDto>
    ): List<ProductDto> {
        if (secureProducts.isEmpty()) return secureProducts
        val baseUrl = SupabaseConfig.url.trimEnd('/')
        val allProductIds = secureProducts.map { it.id }.toSet()

        // 1. Fetch RAW JSON from products & inventory so custom Web columns dropped by DTOs are preserved
        val rawProductsExtra = if (SupabaseConfig.isConfigured) {
            fetchRawTableJson("$baseUrl/rest/v1/products?business_id=eq.$businessId&limit=1000")
                ?.let { arr ->
                    extractExtraSpecFromRawJsonRows(
                        rows = arr,
                        targetProductIds = allProductIds,
                        idKeys = listOf("id"),
                        isChildRowTable = false
                    )
                }
                .orEmpty()
        } else emptyMap()

        val rawInventoryExtra = if (SupabaseConfig.isConfigured) {
            fetchRawTableJson("$baseUrl/rest/v1/inventory?business_id=eq.$businessId&limit=1000")
                ?.let { arr ->
                    extractExtraSpecFromRawJsonRows(
                        rows = arr,
                        targetProductIds = allProductIds,
                        idKeys = listOf("product_id"),
                        isChildRowTable = false
                    )
                }
                .orEmpty()
        } else emptyMap()

        val rawById = if (rawProductsExtra.isEmpty()) {
            runCatching { rest.getProducts("eq.$businessId") }
                .getOrDefault(emptyList())
                .associateBy { it.id }
        } else emptyMap()

        val mergedFromBaseTables = secureProducts.map { prod ->
            var desc = prod.description
            var stockQty = prod.stockQuantity
            rawById[prod.id]?.let { raw ->
                desc = ProductSpecUtils.mergeDescriptionSpecs(primaryDesc = desc, fallbackDesc = raw.description)
            }
            rawProductsExtra[prod.id]?.let { extra ->
                val encoded = extra.toEncodedDescription()
                if (encoded.isNotBlank()) {
                    desc = ProductSpecUtils.mergeDescriptionSpecs(primaryDesc = desc, fallbackDesc = encoded)
                }
                if (stockQty <= 0.0 && (extra.fallbackStockQty ?: 0.0) > 0.0) {
                    stockQty = extra.fallbackStockQty!!
                }
            }
            rawInventoryExtra[prod.id]?.let { extra ->
                val encoded = extra.toEncodedDescription()
                if (encoded.isNotBlank()) {
                    desc = ProductSpecUtils.mergeDescriptionSpecs(primaryDesc = desc, fallbackDesc = encoded)
                }
                if (stockQty <= 0.0 && (extra.fallbackStockQty ?: 0.0) > 0.0) {
                    stockQty = extra.fallbackStockQty!!
                }
            }
            if (desc != prod.description || stockQty != prod.stockQuantity) {
                prod.copy(description = desc, stockQuantity = stockQty)
            } else prod
        }

        // 2. Identify products still missing color, complete per-color stock, OR IMEI numbers
        val alreadyHaveColorStock = mutableSetOf<String>()
        val alreadyHaveImei = mutableSetOf<String>()
        val idsToProbe = mutableSetOf<String>()
        mergedFromBaseTables.forEach { prod ->
            val spec = ProductSpecUtils.parseProductSpec(prod)
            val colorCount = spec.color
                .split(Regex("[,;/•+&]|\\band\\b|\\bএবং\\b", RegexOption.IGNORE_CASE))
                .map { it.trim() }
                .filter { it.isNotBlank() && it != "-" }
                .distinctBy { ProductSpecUtils.canonicalColorAliasKey(it) }
                .size
            val colorStockSum = spec.colorStock.values.sum()
            val qtyMatchesStock = prod.stockQuantity <= 0.0 || colorStockSum >= prod.stockQuantity.toInt()
            val colorStockComplete = spec.colorStock.isNotEmpty() && qtyMatchesStock &&
                (colorCount == 0 || spec.colorStock.size >= colorCount)
            if (colorStockComplete) alreadyHaveColorStock.add(prod.id)
            if (spec.imei.isNotBlank()) alreadyHaveImei.add(prod.id)
            if (!colorStockComplete || spec.imei.isBlank()) {
                idsToProbe.add(prod.id)
            }
        }
        if (idsToProbe.isEmpty()) return mergedFromBaseTables

        val productById = mergedFromBaseTables.associateBy { it.id }
        val extraFromChildTables = fetchExtraColorAndImeiByProduct(
            businessId = businessId,
            targetProductIds = idsToProbe,
            productById = productById,
            alreadyHaveColorStock = alreadyHaveColorStock,
            alreadyHaveImei = alreadyHaveImei
        )
        if (extraFromChildTables.isEmpty()) {
            Log.d("HisabNexaColorSync", "No extra color/stock/IMEI records found in child tables for ${idsToProbe.size} products")
            return mergedFromBaseTables
        }

        return mergedFromBaseTables.map { prod ->
            val found = extraFromChildTables[prod.id]?.takeIf { it.hasAnyData() } ?: return@map prod
            val encoded = found.toEncodedDescription()
            val mergedDesc = if (encoded.isNotBlank()) {
                ProductSpecUtils.mergeDescriptionSpecs(
                    primaryDesc = prod.description,
                    fallbackDesc = encoded
                )
            } else prod.description
            val childQtySum = if (found.hasChildStockRows && found.colorStock.isNotEmpty()) {
                found.colorStock.values.sum().toDouble()
            } else 0.0
            val finalQty = if (prod.stockQuantity <= 0.0 && childQtySum > 0.0) childQtySum else prod.stockQuantity
            if (mergedDesc != prod.description || finalQty != prod.stockQuantity) {
                prod.copy(description = mergedDesc, stockQuantity = finalQty)
            } else prod
        }
    }

    suspend fun getProductsSecurePaged(
        businessId: String,
        limit: Int = 50,
        offset: Int = 0,
        search: String? = null,
        category: String? = null
    ): List<ProductDto> = try {
        val body = buildMap<String, Any?> {
            put("p_business_id", businessId)
            put("p_limit", limit)
            put("p_offset", offset)
            if (!search.isNullOrBlank()) put("p_search", search.trim())
            if (!category.isNullOrBlank() && !category.equals("All", true)) put("p_category", category.trim())
        }
        val rpcRows = rest.getProductsSecurePaged(body)
        val invRows = runCatching { rest.getInventory("eq.$businessId") }.getOrDefault(emptyList())
        val enriched = enrichProductSpecsFromTable(businessId, mergeInventoryIntoProducts(rpcRows, invRows))
        enriched.filterNot { it.sku == SYSTEM_MANUAL_SALE_SKU || it.status.equals("inactive", ignoreCase = true) }
    } catch (e: Exception) {
        val parsed = parseError(e)
        Log.w("HisabNexaSync", "get_products_secure_paged failed, falling back: $parsed")
        val all = getProductsSecure(businessId)
        val filtered = all.filter { prod ->
            val catOk = category.isNullOrBlank() || category.equals("All", true) || prod.categoryName.equals(category, true)
            val qOk = search.isNullOrBlank() ||
                prod.name.contains(search, true) ||
                prod.sku.contains(search, true) ||
                prod.barcode.contains(search, true) ||
                prod.categoryName.contains(search, true)
            catOk && qOk
        }
        if (offset >= filtered.size) emptyList() else filtered.subList(offset, minOf(offset + limit, filtered.size))
    }

    suspend fun reconcileBusinessStock(businessId: String): Result<Unit> = runCatching {
        rest.reconcileBusinessStock(mapOf("p_business_id" to businessId))
        Unit
    }.recoverCatching { throw IllegalStateException(parseError(it), it) }

    suspend fun getProductsSecureRaw(businessId: String): List<ProductDto> {
        val rpcProducts = try {
            rest.getProductsSecure(mapOf("p_business_id" to businessId))
        } catch (e: Exception) {
            Log.w("HisabNexaSync", "get_products_secure RPC failed, falling back to direct table GET: ${parseError(e)}")
            return fetchProductsDirectWithInventory(businessId)
        }
        val invRows = runCatching { rest.getInventory("eq.$businessId") }
            .onFailure { Log.w("HisabNexaSync", "inventory merge fetch failed: ${it.message}") }
            .getOrDefault(emptyList())
        return enrichProductSpecsFromTable(businessId, mergeInventoryIntoProducts(rpcProducts, invRows))
    }

    private suspend fun bestEffortUpsertInventory(
        businessId: String,
        productId: String,
        quantity: Double,
        colorStockNote: String? = null
    ) {
        if (businessId.isBlank() || productId.isBlank() || productId.startsWith("local-")) return
        val nowIso = DateUtils.toEntryTimestampIso(DateUtils.todayKey())
        val basePayload = buildMap<String, Any?> {
            put("business_id", businessId)
            put("product_id", productId)
            put("quantity_on_hand", quantity)
            if (quantity > 0.0) put("last_restocked_at", nowIso)
            put("updated_at", nowIso)
        }
        val cleanColorNote = colorStockNote?.trim().orEmpty()
        if (cleanColorNote.isNotEmpty()) {
            val withColor = basePayload.toMutableMap().apply {
                put("hn_color_stock_note", cleanColorNote)
            }
            val colorRes = runCatching { rest.upsertInventory(body = withColor).ensureSuccess() }
            if (colorRes.isSuccess) return
            Log.w("HisabNexaSync", "inventory upsert with hn_color_stock_note fell back for $productId: ${parseError(colorRes.exceptionOrNull()!!)}")
        }
        runCatching {
            rest.upsertInventory(body = basePayload).ensureSuccess()
        }.onFailure {
            Log.w("HisabNexaSync", "inventory upsert skipped/failed for $productId: ${parseError(it)}")
        }
    }

    suspend fun createProduct(
        businessId: String,
        name: String,
        category: String,
        sku: String,
        barcode: String,
        qrCode: String,
        purchasePrice: Double,
        sellingPrice: Double,
        stockQuantity: Double,
        unit: String,
        minStock: Double,
        imageUrl: String?,
        description: String,
        createdAt: String? = null
    ): Result<ProductDto> = runCatching {
        val body = buildMap<String, Any?> {
            put("business_id", businessId)
            put("name", name.trim())
            put("category_name", category.ifBlank { "General" })
            put("sku", sku.ifBlank { "SKU-${System.currentTimeMillis().toString().takeLast(6)}" })
            put("barcode", barcode.ifBlank { System.currentTimeMillis().toString() })
            put("qr_code", qrCode.ifBlank { "HN-${UUID.randomUUID().toString().take(8).uppercase()}" })
            put("purchase_price", purchasePrice)
            put("selling_price", sellingPrice)
            put("stock_quantity", stockQuantity)
            put("unit", unit.ifBlank { "Pcs" })
            put("min_stock", minStock)
            put("image_url", imageUrl)
            put("description", description)
            if (!createdAt.isNullOrBlank()) put("created_at", createdAt)
        }
        val created = rest.createProduct(body).firstOrNull()
            ?: throw IllegalStateException("Product creation returned empty response")
        val initialColorNote = InventoryValidationUtils.buildInventoryColorStockNote(description)
        // Ensure inventory row exists even if trg_products_sync_inventory is not yet installed on Supabase
        bestEffortUpsertInventory(businessId, created.id, created.stockQuantity, initialColorNote)
        created
    }.recoverCatching {
        val parsed = parseError(it)
        Log.e("HisabNexaSync", "createProduct failed for '$name': $parsed")
        throw IllegalStateException(parsed, it)
    }

    suspend fun updateProduct(id: String, patch: Map<String, Any?>, businessId: String? = null): Result<Unit> = runCatching {
        val safePatch = patch.toMutableMap()
        if (!safePatch.containsKey("updated_at")) {
            safePatch["updated_at"] = DateUtils.toEntryTimestampIso(DateUtils.todayKey())
        }
        rest.updateProduct("eq.$id", safePatch).ensureSuccess()
        val qty = (patch["stock_quantity"] as? Number)?.toDouble()
        val desc = patch["description"] as? String
        val colorNote = desc?.let { InventoryValidationUtils.buildInventoryColorStockNote(it) }
        if (!businessId.isNullOrBlank() && (qty != null || colorNote != null)) {
            val resolvedQty = qty ?: runCatching { rest.getProductById("eq.$id").firstOrNull()?.stockQuantity }.getOrNull()
            if (resolvedQty != null) {
                bestEffortUpsertInventory(businessId, id, resolvedQty, colorNote)
            }
        }
        val editedCost = (patch["purchase_price"] as? Number)?.toDouble()
        if (editedCost != null && editedCost >= 0.0 && !businessId.isNullOrBlank()) {
            bestEffortSyncPurchaseCostForProduct(businessId, id, editedCost)
        }
        Unit
    }.recoverCatching {
        val parsed = parseError(it)
        Log.e("HisabNexaSync", "updateProduct failed for $id: $parsed")
        throw IllegalStateException(parsed, it)
    }

    private suspend fun bestEffortSyncPurchaseCostForProduct(
        businessId: String,
        productId: String,
        newPurchasePrice: Double
    ) {
        if (businessId.isBlank() || productId.isBlank() || productId.startsWith("local-")) return
        runCatching {
            val resp = rest.getPurchaseItemsByProductRaw("eq.$businessId", "eq.$productId")
            if (!resp.isSuccessful) return
            val raw = resp.body()?.string().orEmpty()
            if (raw.isBlank() || raw == "[]") return
            val itemsArr = JSONArray(raw)
            val touchedPurchaseIds = mutableSetOf<String>()
            for (i in 0 until itemsArr.length()) {
                val obj = itemsArr.optJSONObject(i) ?: continue
                val itemId = obj.optString("id").trim()
                val purchaseId = obj.optString("purchase_id").trim()
                val qty = obj.optDouble("quantity", 0.0)
                val oldCost = obj.optDouble("purchase_price", 0.0)
                if (itemId.isBlank() || purchaseId.isBlank() || qty <= 0.0) continue
                if (kotlin.math.abs(oldCost - newPurchasePrice) < 0.009) continue
                val lineTotal = CurrencyFormatter.round2(qty * newPurchasePrice)
                val patchRes = rest.updatePurchaseItem(
                    "eq.$itemId",
                    mapOf(
                        "purchase_price" to newPurchasePrice,
                        "line_total" to lineTotal
                    )
                )
                if (patchRes.isSuccessful) {
                    touchedPurchaseIds += purchaseId
                } else {
                    Log.w("HisabNexaSync", "purchase_items PATCH skipped (RLS/status ${patchRes.code()}) for $itemId")
                    return
                }
            }
            if (touchedPurchaseIds.isEmpty()) return
            val purchases = rest.getPurchases("eq.$businessId", limit = 200).associateBy { it.id }
            touchedPurchaseIds.forEach { purId ->
                val pItemsResp = rest.getPurchaseItemsByPurchaseIdRaw("eq.$businessId", "eq.$purId")
                if (!pItemsResp.isSuccessful) return@forEach
                val pItemsRaw = pItemsResp.body()?.string().orEmpty()
                if (pItemsRaw.isBlank()) return@forEach
                val pItemsArr = JSONArray(pItemsRaw)
                var newSubtotal = 0.0
                for (j in 0 until pItemsArr.length()) {
                    val pObj = pItemsArr.optJSONObject(j) ?: continue
                    val lt = pObj.optDouble("line_total", Double.NaN)
                    newSubtotal += if (!lt.isNaN()) lt else pObj.optDouble("quantity", 0.0) * pObj.optDouble("purchase_price", 0.0)
                }
                newSubtotal = CurrencyFormatter.round2(newSubtotal)
                val existingPur = purchases[purId]
                val discount = existingPur?.discountAmount ?: 0.0
                val newGrand = CurrencyFormatter.round2((newSubtotal - discount).coerceAtLeast(0.0))
                val wasFullyPaid = existingPur != null && existingPur.dueAmount <= 0.01
                val nextPaid = if (wasFullyPaid) newGrand else (existingPur?.paidAmount ?: newGrand).coerceAtMost(newGrand)
                val nextDue = CurrencyFormatter.round2((newGrand - nextPaid).coerceAtLeast(0.0))
                val purPatch = mapOf(
                    "subtotal" to newSubtotal,
                    "grand_total" to newGrand,
                    "paid_amount" to nextPaid,
                    "due_amount" to nextDue
                )
                val purRes = rest.updatePurchase("eq.$purId", purPatch)
                if (!purRes.isSuccessful) {
                    Log.w("HisabNexaSync", "purchases PATCH skipped (status ${purRes.code()}) for $purId")
                }
            }
        }.onFailure {
            Log.w("HisabNexaSync", "bestEffortSyncPurchaseCostForProduct skipped for $productId: ${parseError(it)}")
        }
    }

    suspend fun deleteProduct(id: String): Result<Unit> = runCatching {
        try {
            rest.deleteProduct("eq.$id").ensureSuccess()
        } catch (t: Throwable) {
            val msg = parseError(t).lowercase()
            if (msg.contains("foreign key") || msg.contains("23503") || msg.contains("restrict") || msg.contains("violates") || msg.contains("referenced") || (t is HttpException && t.code() == 409)) {
                rest.updateProduct("eq.$id", mapOf("status" to "inactive", "stock_quantity" to 0.0)).ensureSuccess()
            } else {
                throw t
            }
        }
        Unit
    }.recoverCatching { throw IllegalStateException(parseError(it), it) }

    suspend fun adjustStock(
        businessId: String,
        productId: String,
        movementType: String,
        delta: Double,
        note: String,
        updatedDescription: String? = null
    ): Result<Unit> = runCatching {
        val cleanDesc = updatedDescription?.trim().orEmpty()
        val colorStockNote = cleanDesc.takeIf { it.isNotBlank() }
            ?.let { InventoryValidationUtils.buildInventoryColorStockNote(it) }
        var usedMetaAtomic = false
        if (cleanDesc.isNotBlank()) {
            try {
                rest.adjustStockWithMetaAtomic(
                    buildMap {
                        put("p_business_id", businessId)
                        put("p_product_id", productId)
                        put("p_movement_type", movementType)
                        put("p_quantity_delta", delta)
                        put("p_note", note)
                        put("p_description", cleanDesc)
                        if (!colorStockNote.isNullOrBlank()) put("p_color_stock_note", colorStockNote)
                    }
                )
                usedMetaAtomic = true
            } catch (e: Exception) {
                val parsed = parseError(e)
                val missingRpc = parsed.contains("PGRST202", ignoreCase = true) ||
                    parsed.contains("42883", ignoreCase = true) ||
                    parsed.contains("Could not find the function", ignoreCase = true) ||
                    parsed.contains("does not exist", ignoreCase = true)
                if (!missingRpc) throw e
                Log.w("HisabNexaSync", "adjust_stock_with_meta_atomic missing, falling back to adjust_stock_atomic: $parsed")
            }
        }
        if (!usedMetaAtomic) {
            try {
                rest.adjustStockAtomic(
                    mapOf(
                        "p_business_id" to businessId,
                        "p_product_id" to productId,
                        "p_movement_type" to movementType,
                        "p_quantity_delta" to delta,
                        "p_note" to note
                    )
                )
                if (cleanDesc.isNotBlank()) {
                    val nowIso = DateUtils.toEntryTimestampIso(DateUtils.todayKey())
                    runCatching {
                        rest.updateProduct(
                            "eq.$productId",
                            mapOf("description" to cleanDesc, "updated_at" to nowIso)
                        ).ensureSuccess()
                    }.onFailure {
                        Log.w("HisabNexaSync", "description sync after adjustStock failed for $productId: ${parseError(it)}")
                    }
                    val latestQty = runCatching { rest.getProductById("eq.$productId").firstOrNull()?.stockQuantity }.getOrNull()
                    if (latestQty != null) {
                        bestEffortUpsertInventory(businessId, productId, latestQty, colorStockNote)
                    }
                }
            } catch (e: Exception) {
                val parsed = parseError(e)
                val missingRpc = parsed.contains("PGRST202", ignoreCase = true) ||
                    parsed.contains("42883", ignoreCase = true) ||
                    parsed.contains("Could not find the function", ignoreCase = true) ||
                    parsed.contains("does not exist", ignoreCase = true)
                if (!missingRpc) throw e
                Log.w("HisabNexaSync", "adjust_stock_atomic missing, falling back to direct PATCH: $parsed")
                val current = rest.getProductById("eq.$productId").firstOrNull()
                    ?: throw IllegalStateException("Product not found on server for stock adjustment")
                if (current.stockQuantity + delta < -0.0001) {
                    throw IllegalStateException("Insufficient stock available (available: ${current.stockQuantity})")
                }
                val nextStock = (current.stockQuantity + delta).coerceAtLeast(0.0)
                val nowIso = DateUtils.toEntryTimestampIso(DateUtils.todayKey())
                val patchBody = buildMap<String, Any?> {
                    put("stock_quantity", nextStock)
                    put("updated_at", nowIso)
                    if (cleanDesc.isNotBlank()) put("description", cleanDesc)
                }
                rest.updateProduct("eq.$productId", patchBody).ensureSuccess()
                bestEffortUpsertInventory(businessId, productId, nextStock, colorStockNote)
            }
        }
        Unit
    }.recoverCatching {
        val parsed = parseError(it)
        Log.e("HisabNexaSync", "adjustStock failed for $productId: $parsed")
        throw IllegalStateException(parsed, it)
    }

    suspend fun getStockMovements(
        businessId: String,
        limit: Int = com.example.core.util.StockSyncUtils.DEFAULT_MOVEMENTS_PAGE_SIZE,
        offset: Int = 0
    ): List<StockMovementDto> =
        rest.getStockMovements("eq.$businessId", limit = limit, offset = offset)

    suspend fun createSaleAtomic(
        businessId: String,
        customerId: String?,
        customerName: String,
        customerPhone: String,
        items: List<PosCartItem>,
        overallDiscount: Double,
        vatPercent: Double,
        paidAmount: Double,
        paymentMethod: String,
        notes: String,
        saleDateIso: String? = null
    ): Result<Map<String, Any?>> = runCatching {
        val itemsArray = JSONArray().apply {
            items.forEach { item ->
                put(
                    JSONObject().apply {
                        put("product_id", item.product.id)
                        put("custom_name", item.customName.trim())
                        put("quantity", item.quantity)
                        put("unit_price", item.unitPrice)
                        put("purchase_price", item.purchasePrice.coerceAtLeast(0.0))
                        put("discount_amount", item.discountAmount)
                    }
                )
            }
        }

        fun buildArgs(includeSaleDate: Boolean): JSONObject = JSONObject().apply {
            put("p_business_id", businessId)
            put("p_customer_id", customerId?.takeIf { it.isNotBlank() } ?: JSONObject.NULL)
            put("p_customer_name", customerName)
            put("p_customer_phone", customerPhone)
            put("p_items", itemsArray)
            put("p_overall_discount", overallDiscount)
            put("p_vat_percent", vatPercent)
            put("p_paid_amount", paidAmount)
            put("p_payment_method", paymentMethod)
            put("p_notes", notes)
            if (includeSaleDate && !saleDateIso.isNullOrBlank()) {
                put("p_sale_date", saleDateIso)
            }
        }

        if (!saleDateIso.isNullOrBlank()) {
            try {
                rest.createSaleAtomic(buildArgs(includeSaleDate = true).toJsonRequestBody())
            } catch (e: Exception) {
                val parsed = parseError(e)
                if (parsed.contains("PGRST202", ignoreCase = true) ||
                    parsed.contains("Could not find the function", ignoreCase = true) ||
                    parsed.contains("function", ignoreCase = true)
                ) {
                    rest.createSaleAtomic(buildArgs(includeSaleDate = false).toJsonRequestBody())
                } else {
                    throw e
                }
            }
        } else {
            rest.createSaleAtomic(buildArgs(includeSaleDate = false).toJsonRequestBody())
        }
    }.recoverCatching { throw IllegalStateException(parseError(it), it) }

    suspend fun createPurchaseAtomic(
        businessId: String,
        supplierId: String?,
        supplierName: String,
        supplierPhone: String,
        items: List<PurchaseCartItem>,
        discountAmount: Double,
        paidAmount: Double,
        paymentMethod: String,
        notes: String
    ): Result<Map<String, Any?>> = runCatching {
        val itemsArray = JSONArray().apply {
            items.forEach { item ->
                put(
                    JSONObject().apply {
                        put("product_id", item.product.id)
                        put("quantity", item.quantity)
                        put("purchase_price", item.purchasePrice)
                    }
                )
            }
        }
        val body = JSONObject().apply {
            put("p_business_id", businessId)
            put("p_supplier_id", supplierId?.takeIf { it.isNotBlank() } ?: JSONObject.NULL)
            put("p_supplier_name", supplierName)
            put("p_supplier_phone", supplierPhone)
            put("p_items", itemsArray)
            put("p_discount_amount", discountAmount)
            put("p_paid_amount", paidAmount)
            put("p_payment_method", paymentMethod)
            put("p_notes", notes)
        }
        rest.createPurchaseAtomic(body.toJsonRequestBody())
    }.recoverCatching { throw IllegalStateException(parseError(it), it) }

    suspend fun processSaleReturn(businessId: String, saleId: String, productId: String, quantity: Double, refundAmount: Double, reason: String): Result<Unit> = runCatching {
        val body = JSONObject().apply {
            put("p_business_id", businessId)
            put("p_sale_id", saleId)
            put("p_product_id", productId)
            put("p_quantity", quantity)
            put("p_refund_amount", refundAmount)
            put("p_reason", reason)
        }
        rest.processSaleReturnAtomic(body.toJsonRequestBody())
        Unit
    }.recoverCatching { throw IllegalStateException(parseError(it), it) }

    suspend fun recordPayment(businessId: String, partyType: String, partyId: String, amount: Double, method: String, note: String): Result<Unit> = runCatching {
        val body = JSONObject().apply {
            put("p_business_id", businessId)
            put("p_party_type", partyType)
            put("p_party_id", partyId)
            put("p_amount", amount)
            put("p_payment_method", method)
            put("p_note", note)
        }
        rest.recordPaymentAtomic(body.toJsonRequestBody())
        Unit
    }.recoverCatching { throw IllegalStateException(parseError(it), it) }

    suspend fun settleUnlinkedSaleDue(
        businessId: String,
        saleIds: List<String>,
        customerName: String,
        amount: Double,
        method: String,
        note: String
    ): Result<Unit> = runCatching {
        val arr = org.json.JSONArray()
        saleIds.forEach { arr.put(it) }
        val body = JSONObject().apply {
            put("p_business_id", businessId)
            put("p_sale_ids", arr)
            put("p_customer_name", customerName)
            put("p_amount", amount)
            put("p_payment_method", method)
            put("p_note", note)
        }
        rest.settleUnlinkedSaleDueAtomic(body.toJsonRequestBody())
        Unit
    }.recoverCatching { throw IllegalStateException(parseError(it), it) }

    suspend fun getSales(
        businessId: String,
        limit: Int = com.example.core.util.StockSyncUtils.DEFAULT_SALES_PAGE_SIZE,
        offset: Int = 0
    ): List<SaleDto> =
        rest.getSales("eq.$businessId", limit = limit, offset = offset)

    suspend fun getSalesByCustomer(businessId: String, customerId: String): List<SaleDto> =
        rest.getSalesByCustomer("eq.$businessId", "eq.$customerId")

    suspend fun getSalesByCustomerName(businessId: String, customerName: String): List<SaleDto> {
        val safe = customerName.trim().replace(Regex("[*,()]"), "")
        if (safe.isBlank()) return emptyList()
        return rest.getSalesByCustomerName("eq.$businessId", "ilike.$safe")
    }

    suspend fun getSaleItemsBySaleIds(businessId: String, saleIds: List<String>): List<SaleItemDto> {
        val remoteIds = saleIds.map { it.trim() }.filter { it.isNotBlank() && !it.startsWith("local-") }.distinct()
        if (remoteIds.isEmpty()) return emptyList()
        val results = mutableListOf<SaleItemDto>()
        remoteIds.chunked(25).forEach { chunk ->
            val inFilter = "in.(${chunk.joinToString(",")})"
            val rawRows = runCatching {
                val resp = rest.getSaleItemsBySaleIdsRaw("eq.$businessId", inFilter)
                if (!resp.isSuccessful) return@runCatching null
                val body = resp.body()?.string().orEmpty()
                if (body.isBlank()) return@runCatching emptyList<SaleItemDto>()
                parseSaleItemsFromRawJson(body)
            }.getOrNull()
            if (rawRows != null) {
                results.addAll(rawRows)
            } else {
                results.addAll(rest.getSaleItemsBySaleIds("eq.$businessId", inFilter))
            }
        }
        return results
    }

    private fun parseSaleItemsFromRawJson(rawJson: String): List<SaleItemDto> {
        val arr = JSONArray(rawJson)
        val out = mutableListOf<SaleItemDto>()

        fun optCleanStr(obj: JSONObject, vararg keys: String): String? {
            for (k in keys) {
                if (!obj.has(k) || obj.isNull(k)) continue
                val v = obj.opt(k) ?: continue
                val s = when (v) {
                    is String -> v.trim()
                    is Number, is Boolean -> v.toString().trim()
                    is JSONArray -> {
                        val parts = mutableListOf<String>()
                        for (j in 0 until v.length()) {
                            val elem = v.opt(j)?.toString()?.trim().orEmpty()
                            if (elem.isNotBlank() && !elem.equals("null", true)) parts += elem
                        }
                        parts.joinToString(", ")
                    }
                    else -> v.toString().trim()
                }
                if (s.isNotBlank() && !s.equals("null", true)) return s
            }
            return null
        }

        fun scanObjectForExtraMeta(
            obj: JSONObject,
            depth: Int,
            foundColors: MutableList<String>,
            foundImeis: MutableList<String>,
            foundLicenses: MutableList<String>,
            foundRam: MutableList<String>,
            foundRom: MutableList<String>
        ) {
            if (depth > 3) return
            val keys = obj.keys()
            while (keys.hasNext()) {
                val rk = keys.next()
                val k = rk.trim().lowercase()
                val rv = obj.opt(rk) ?: continue
                if (rv == JSONObject.NULL) continue
                if (rv is JSONObject) {
                    scanObjectForExtraMeta(rv, depth + 1, foundColors, foundImeis, foundLicenses, foundRam, foundRom)
                    continue
                }
                val sVal = when (rv) {
                    is JSONArray -> {
                        val parts = mutableListOf<String>()
                        for (j in 0 until rv.length()) {
                            val el = rv.opt(j)
                            if (el is JSONObject) {
                                scanObjectForExtraMeta(el, depth + 1, foundColors, foundImeis, foundLicenses, foundRam, foundRom)
                            } else {
                                val es = el?.toString()?.trim().orEmpty()
                                if (es.isNotBlank() && !es.equals("null", true)) parts += es
                            }
                        }
                        parts.joinToString(", ")
                    }
                    else -> rv.toString().trim()
                }
                if (sVal.isBlank() || sVal.equals("null", true)) continue
                when {
                    k in setOf("color", "colour", "color_name", "colour_name", "selected_color", "product_color", "variant_color", "shade", "finish", "কালার", "রঙ", "রং") ||
                        ((k.contains("color") || k.contains("colour") || k.contains("কালার")) &&
                            !k.contains("stock") && !k.contains("qty") && !k.contains("code") && !k.contains("hex") && !k.contains("bg")) -> {
                        if (sVal !in foundColors) foundColors += sVal
                    }
                    k in setOf("license", "licence", "license_no", "licence_no", "license_number", "licence_number", "license_key", "licence_key", "lic_no", "লাইসেন্স", "লাইসেন্স নং", "লাইসেন্স নাম্বার", "লাইসেন্স নম্বর") ||
                        k.contains("license") || k.contains("licence") || k.contains("লাইসেন্স") -> {
                        if (sVal !in foundLicenses) foundLicenses += sVal
                    }
                    k in setOf("imei", "emei", "imei_no", "imei_number", "imei_numbers", "imeis", "imei_1", "imei_2", "imei1", "imei2", "serial", "serial_no", "serial_number", "serial_numbers", "serials", "আইএমইআই", "ইএমআই", "সিরিয়াল", "সিরিয়াল") ||
                        k.contains("imei") || k.contains("emei") || k.contains("serial") -> {
                        if (sVal !in foundImeis) foundImeis += sVal
                    }
                    k == "ram" || k == "ram_gb" || k == "র‍্যাম" || k == "র্যাম" -> {
                        if (sVal !in foundRam) foundRam += sVal
                    }
                    k == "rom" || k == "rom_gb" || k == "storage" || k == "internal_storage" || k == "রম" || k == "স্টোরেজ" -> {
                        if (sVal !in foundRom) foundRom += sVal
                    }
                    k in setOf("notes", "note", "details", "description", "variant", "meta", "metadata", "attributes", "specs", "custom_fields") &&
                        sVal.trim().startsWith("{") && sVal.trim().endsWith("}") -> {
                        runCatching {
                            scanObjectForExtraMeta(JSONObject(sVal), depth + 1, foundColors, foundImeis, foundLicenses, foundRam, foundRom)
                        }
                    }
                }
            }
        }

        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val foundColors = mutableListOf<String>()
            val foundImeis = mutableListOf<String>()
            val foundLicenses = mutableListOf<String>()
            val foundRam = mutableListOf<String>()
            val foundRom = mutableListOf<String>()
            scanObjectForExtraMeta(obj, 0, foundColors, foundImeis, foundLicenses, foundRam, foundRom)

            val directColor = optCleanStr(obj, "color", "color_name", "selected_color", "product_color", "variant_color")
                ?: foundColors.firstOrNull()
            val directImei = optCleanStr(obj, "imei", "imei_number", "imei_no")
                ?: foundImeis.firstOrNull()
            val directSerial = optCleanStr(obj, "serial_number", "serial_no", "serial")
            val directLicense = optCleanStr(obj, "license_number", "license_no", "license", "licence_number", "licence_no", "license_key", "licence_key")
                ?: foundLicenses.firstOrNull()
            val directRam = optCleanStr(obj, "ram", "ram_gb") ?: foundRam.firstOrNull()
            val directRom = optCleanStr(obj, "rom", "rom_gb", "storage") ?: foundRom.firstOrNull()
            val unitCostVal = if (obj.has("unit_cost_snapshot") && !obj.isNull("unit_cost_snapshot")) {
                obj.optDouble("unit_cost_snapshot").takeIf { it.isFinite() }
            } else null

            out += SaleItemDto(
                id = optCleanStr(obj, "id").orEmpty(),
                businessId = optCleanStr(obj, "business_id").orEmpty(),
                saleId = optCleanStr(obj, "sale_id").orEmpty(),
                productId = optCleanStr(obj, "product_id").orEmpty(),
                productName = optCleanStr(obj, "product_name").orEmpty(),
                sku = optCleanStr(obj, "sku").orEmpty(),
                quantity = obj.optDouble("quantity", 0.0).takeIf { it.isFinite() } ?: 0.0,
                unitPrice = obj.optDouble("unit_price", 0.0).takeIf { it.isFinite() } ?: 0.0,
                discountAmount = obj.optDouble("discount_amount", 0.0).takeIf { it.isFinite() } ?: 0.0,
                lineTotal = obj.optDouble("line_total", 0.0).takeIf { it.isFinite() } ?: 0.0,
                unitCostSnapshot = unitCostVal,
                customName = optCleanStr(obj, "custom_name"),
                color = directColor,
                ram = directRam,
                rom = directRom,
                storage = optCleanStr(obj, "storage"),
                imei = directImei,
                serialNumber = directSerial,
                variant = optCleanStr(obj, "variant"),
                notes = optCleanStr(obj, "notes", "note"),
                details = optCleanStr(obj, "details", "description"),
                licenseNumber = directLicense,
                licenseNo = optCleanStr(obj, "license_no"),
                license = optCleanStr(obj, "license"),
                licenceNumber = optCleanStr(obj, "licence_number"),
                licenceNo = optCleanStr(obj, "licence_no"),
                licenseKey = optCleanStr(obj, "license_key"),
                imeiNumber = optCleanStr(obj, "imei_number"),
                imeiNo = optCleanStr(obj, "imei_no"),
                colorName = optCleanStr(obj, "color_name"),
                selectedColor = optCleanStr(obj, "selected_color"),
                productColor = optCleanStr(obj, "product_color"),
                variantColor = optCleanStr(obj, "variant_color")
            )
        }
        return out
    }

    suspend fun getPurchases(
        businessId: String,
        limit: Int = com.example.core.util.StockSyncUtils.DEFAULT_PURCHASES_PAGE_SIZE,
        offset: Int = 0
    ): List<PurchaseDto> =
        rest.getPurchases("eq.$businessId", limit = limit, offset = offset)

    suspend fun getInvoices(
        businessId: String,
        limit: Int = com.example.core.util.StockSyncUtils.DEFAULT_INVOICES_PAGE_SIZE,
        offset: Int = 0
    ): List<InvoiceDto> =
        rest.getInvoices("eq.$businessId", limit = limit, offset = offset)

    suspend fun getInvoicesBySaleIds(businessId: String, saleIds: List<String>): List<InvoiceDto> {
        val remoteIds = saleIds.map { it.trim() }.filter { it.isNotBlank() && !it.startsWith("local-") }.distinct()
        if (remoteIds.isEmpty()) return emptyList()
        val results = mutableListOf<InvoiceDto>()
        remoteIds.chunked(25).forEach { chunk ->
            val inFilter = "in.(${chunk.joinToString(",")})"
            results.addAll(rest.getInvoicesBySaleIds("eq.$businessId", inFilter))
        }
        return results
    }

    suspend fun getInvoicesByCustomerName(businessId: String, customerName: String): List<InvoiceDto> {
        val safe = customerName.trim().replace(Regex("[*,()]"), "")
        if (safe.isBlank()) return emptyList()
        return rest.getInvoicesByCustomerName("eq.$businessId", "ilike.$safe")
    }
    suspend fun getSalesReturns(businessId: String): List<SaleReturnDto> = rest.getSalesReturns("eq.$businessId")
    suspend fun getExpenses(businessId: String): List<ExpenseDto> = rest.getExpenses("eq.$businessId")
    suspend fun getIncome(businessId: String): List<IncomeDto> = rest.getIncome("eq.$businessId")
    suspend fun getPayments(businessId: String): List<PaymentDto> = rest.getPayments("eq.$businessId")
    suspend fun getNotifications(): List<NotificationDto> = rest.getNotifications()

    suspend fun markNotificationRead(id: String) {
        runCatching { rest.markNotificationRead("eq.$id") }
    }

    suspend fun createExpense(businessId: String, category: String, amount: Double, date: String, method: String, desc: String): Result<ExpenseDto> = runCatching {
        rest.createExpense(
            mapOf(
                "business_id" to businessId,
                "category" to category,
                "amount" to amount,
                "expense_date" to date,
                "payment_method" to method,
                "description" to desc
            )
        ).firstOrNull() ?: throw IllegalStateException("Expense creation returned empty response")
    }.recoverCatching { throw IllegalStateException(parseError(it), it) }

    suspend fun updateExpense(
        id: String,
        category: String,
        amount: Double,
        date: String,
        method: String,
        desc: String
    ): Result<Unit> = runCatching {
        rest.updateExpense(
            "eq.$id",
            mapOf(
                "category" to category.trim(),
                "amount" to amount,
                "expense_date" to date.trim(),
                "payment_method" to method.trim(),
                "description" to desc.trim()
            )
        ).ensureSuccess()
        Unit
    }.recoverCatching { throw IllegalStateException(parseError(it), it) }

    suspend fun deleteExpense(id: String): Result<Unit> = runCatching {
        rest.deleteExpense("eq.$id").ensureSuccess()
        Unit
    }.recoverCatching { throw IllegalStateException(parseError(it), it) }

    suspend fun createIncome(businessId: String, category: String, amount: Double, date: String, method: String, desc: String): Result<IncomeDto> = runCatching {
        rest.createIncome(
            mapOf(
                "business_id" to businessId,
                "category" to category,
                "amount" to amount,
                "income_date" to date,
                "payment_method" to method,
                "description" to desc
            )
        ).firstOrNull() ?: throw IllegalStateException("Income creation returned empty response")
    }.recoverCatching { throw IllegalStateException(parseError(it), it) }

    suspend fun getCashEntries(businessId: String): Result<List<CashEntryDto>> = runCatching {
        rest.getCashEntries("eq.$businessId")
    }.recoverCatching { throw IllegalStateException(parseError(it), it) }

    suspend fun createCashEntry(
        businessId: String,
        kind: String,
        amount: Double,
        entryDate: String,
        channel: String,
        accountNameOrNumber: String,
        transactionId: String,
        invoiceNumber: String,
        note: String,
        receiptUrl: String?
    ): Result<CashEntryDto> = runCatching {
        val payload = linkedMapOf<String, Any?>(
            "business_id" to businessId,
            "kind" to kind,
            "amount" to amount,
            "entry_date" to entryDate,
            "channel" to channel,
            "account_name_or_number" to accountNameOrNumber.trim(),
            "transaction_id" to transactionId.trim(),
            "invoice_number" to invoiceNumber.trim(),
            "note" to note.trim(),
            "receipt_url" to receiptUrl?.takeIf { it.isNotBlank() }
        )
        rest.createCashEntry(payload).firstOrNull()
            ?: throw IllegalStateException("Cash entry creation returned empty response")
    }.recoverCatching { throw IllegalStateException(parseError(it), it) }

    suspend fun deleteCashEntry(id: String): Result<Unit> = runCatching {
        rest.deleteCashEntry("eq.$id").ensureSuccess()
        Unit
    }.recoverCatching { throw IllegalStateException(parseError(it), it) }

    /**
     * Best-effort cloud wipe of all accounting records for a business.
     * Deletes dependent tables first; each call runs independently so RLS restrictions on one table do not block others.
     */
    suspend fun wipeBusinessAccountingData(businessId: String) {
        val filter = "eq.$businessId"
        val ops: List<suspend () -> Unit> = listOf(
            { rest.deleteSalesReturnsByBusiness(filter) },
            { rest.deleteInvoicesByBusiness(filter) },
            { rest.deleteSalesByBusiness(filter) },
            { rest.deletePurchasesByBusiness(filter) },
            { rest.deletePaymentsByBusiness(filter) },
            { rest.deleteExpensesByBusiness(filter) },
            { rest.deleteIncomeByBusiness(filter) },
            { rest.deleteCashEntriesByBusiness(filter) },
            { rest.deleteStockMovementsByBusiness(filter) },
            { rest.deleteProductsByBusiness(filter) },
            { rest.deleteCustomersByBusiness(filter) },
            { rest.deleteSuppliersByBusiness(filter) }
        )
        ops.forEach { op -> runCatching { op() } }
    }

    suspend fun submitSubscriptionPayment(businessId: String, method: String, senderNumber: String, trxId: String, requestType: String = "new"): Result<Unit> = runCatching {
        rest.submitSubscriptionPayment(
            mapOf(
                "p_business_id" to businessId,
                "p_payment_method" to method,
                "p_sender_number" to senderNumber.trim(),
                "p_transaction_id" to trxId.trim(),
                "p_request_type" to requestType
            )
        )
        Unit
    }.recoverCatching { throw IllegalStateException(parseError(it), it) }

    suspend fun getSubscriptionRequests(): List<SubscriptionRequestDto> = rest.getSubscriptionRequests()
    suspend fun getSubscriptionHistory(): List<SubscriptionHistoryDto> = rest.getSubscriptions()
    suspend fun getAllProfiles(): List<ProfileDto> = rest.getAllProfiles()
    suspend fun getAllBusinesses(): List<BusinessDto> = rest.getBusinesses()
    suspend fun getAuditLogs(): List<AdminAuditLogDto> = rest.getAuditLogs()

    suspend fun adminReviewSubscription(requestId: String, action: String, reason: String = ""): Result<Unit> = runCatching {
        rest.adminReviewSubscription(mapOf("p_request_id" to requestId, "p_action" to action, "p_reason" to reason))
        Unit
    }.recoverCatching { throw IllegalStateException(parseError(it), it) }

    suspend fun getAllNotificationsAdmin(): List<NotificationDto> = rest.getAllNotificationsAdmin()

    suspend fun getAdminClientMetrics(): Map<String, AdminClientMetricsDto> = runCatching {
        rest.adminGetAllClientMetrics().associateBy { it.businessId }
    }.getOrDefault(emptyMap())

    suspend fun adminUpdateBusinessStatus(
        businessId: String,
        action: String,
        reason: String = "",
        durationMonths: Int? = null
    ): Result<Unit> = runCatching {
        try {
            rest.adminUpdateBusinessStatus(
                mapOf(
                    "p_business_id" to businessId,
                    "p_action" to action,
                    "p_reason" to reason.trim(),
                    "p_duration_months" to durationMonths
                )
            )
            Unit
        } catch (rpcErr: Throwable) {
            val raw = parseError(rpcErr)
            if (raw.contains("PGRST202", ignoreCase = true) || raw.contains("Could not find the function", ignoreCase = true)) {
                val now = java.util.Date()
                val fmt = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US).apply {
                    timeZone = java.util.TimeZone.getTimeZone("UTC")
                }
                val cal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC")).apply {
                    time = now
                    add(java.util.Calendar.MONTH, (durationMonths ?: 12).coerceAtLeast(1))
                }
                val patch = when (action.lowercase()) {
                    "approve", "renew" -> mapOf<String, Any?>(
                        "subscription_status" to "active",
                        "subscription_start_at" to fmt.format(now),
                        "subscription_expires_at" to fmt.format(cal.time)
                    )
                    "unblock" -> mapOf<String, Any?>("subscription_status" to "active")
                    "block", "suspend" -> mapOf<String, Any?>("subscription_status" to "suspended")
                    "reject" -> mapOf<String, Any?>("subscription_status" to "rejected")
                    else -> mapOf<String, Any?>("subscription_status" to "pending")
                }
                rest.updateBusiness("eq.$businessId", patch).ensureSuccess()
                Unit
            } else {
                throw rpcErr
            }
        }
    }.recoverCatching { throw IllegalStateException(parseError(it), it) }

    suspend fun adminResetUserPassword(userId: String, newPassword: String): Result<Unit> = runCatching {
        rest.adminResetUserPassword(
            mapOf(
                "p_user_id" to userId,
                "p_new_password" to newPassword
            )
        )
        Unit
    }.recoverCatching {
        val raw = parseError(it)
        if (raw.contains("PGRST202", ignoreCase = true) || raw.contains("Could not find the function", ignoreCase = true)) {
            throw IllegalStateException("পাসওয়ার্ড রিসেট সক্রিয় করতে আপডেট করা SQL স্কিমাটি একবার Supabase SQL Editor-এ চালান।", it)
        }
        throw IllegalStateException(raw, it)
    }

    suspend fun adminSendNotice(
        businessId: String?,
        userId: String?,
        title: String,
        message: String
    ): Result<Unit> = runCatching {
        try {
            rest.adminSendNotice(
                mapOf(
                    "p_business_id" to businessId,
                    "p_user_id" to userId,
                    "p_title" to title.trim(),
                    "p_message" to message.trim()
                )
            )
            Unit
        } catch (rpcErr: Throwable) {
            val raw = parseError(rpcErr)
            if (raw.contains("PGRST202", ignoreCase = true) || raw.contains("Could not find the function", ignoreCase = true)) {
                rest.insertNotification(
                    mapOf(
                        "business_id" to businessId,
                        "user_id" to userId,
                        "type" to "admin_notice",
                        "title" to title.trim().ifBlank { "অ্যাডমিন নোটিস" },
                        "message" to message.trim()
                    )
                )
                Unit
            } else {
                throw rpcErr
            }
        }
    }.recoverCatching { throw IllegalStateException(parseError(it), it) }

    suspend fun insertBusinessNotification(
        businessId: String,
        userId: String,
        type: String,
        title: String,
        message: String
    ): Result<Unit> = runCatching {
        if (businessId.isBlank() || userId.isBlank()) return@runCatching
        rest.insertNotification(
            mapOf(
                "business_id" to businessId,
                "user_id" to userId,
                "type" to type,
                "title" to title.trim(),
                "message" to message.trim()
            )
        )
        Unit
    }

    suspend fun adminDeleteClient(
        businessId: String,
        deleteOwner: Boolean = true
    ): Result<Boolean> = runCatching {
        try {
            val res = rest.adminDeleteClient(
                mapOf(
                    "p_business_id" to businessId,
                    "p_delete_owner" to deleteOwner
                )
            )
            (res["deleted_owner"] as? Boolean) ?: false
        } catch (rpcErr: Throwable) {
            val raw = parseError(rpcErr)
            if (raw.contains("PGRST202", ignoreCase = true) || raw.contains("Could not find the function", ignoreCase = true)) {
                try {
                    rest.deleteBusiness("eq.$businessId").ensureSuccess()
                    false
                } catch (delErr: Throwable) {
                    throw IllegalStateException(
                        "ক্লায়েন্ট ডিলিট সক্রিয় করতে আপডেট করা SQL স্কিমাটি একবার Supabase SQL Editor-এ চালান।",
                        delErr
                    )
                }
            } else {
                throw rpcErr
            }
        }
    }.recoverCatching {
        val msg = it.message
        if (msg != null && msg.contains("SQL Editor")) throw it
        throw IllegalStateException(parseError(it), it)
    }

    suspend fun requestSubscriptionRenewal(businessId: String, phone: String, note: String = ""): Result<Unit> = runCatching {
        try {
            rest.requestSubscriptionRenewal(
                mapOf(
                    "p_business_id" to businessId,
                    "p_note" to note.trim()
                )
            )
            Unit
        } catch (rpcErr: Throwable) {
            val raw = parseError(rpcErr)
            if (raw.contains("PGRST202", ignoreCase = true) || raw.contains("Could not find the function", ignoreCase = true)) {
                rest.submitSubscriptionPayment(
                    mapOf(
                        "p_business_id" to businessId,
                        "p_payment_method" to "bkash",
                        "p_sender_number" to phone.trim().ifBlank { "CONTACT" },
                        "p_transaction_id" to note.trim().ifBlank { "RENEW-${System.currentTimeMillis() % 100000}" },
                        "p_request_type" to "renewal"
                    )
                )
                Unit
            } else {
                throw rpcErr
            }
        }
    }.recoverCatching { throw IllegalStateException(parseError(it), it) }

    suspend fun adminUpdateAppSettings(patch: Map<String, Any?>): Result<Unit> = runCatching {
        rest.updateAppSettings(patch = patch)
        Unit
    }.recoverCatching { throw IllegalStateException(parseError(it), it) }

    suspend fun updateBusinessProfile(
        businessId: String,
        name: String,
        phone: String,
        address: String,
        logoUrl: String? = null
    ): Result<Unit> = runCatching {
        val patch = mutableMapOf<String, Any?>(
            "name" to name.trim(),
            "phone" to phone.trim(),
            "address" to address.trim()
        )
        if (!logoUrl.isNullOrBlank()) {
            patch["logo_url"] = logoUrl.trim()
        }
        rest.updateBusiness("eq.$businessId", patch).ensureSuccess()
        Unit
    }.recoverCatching { throw IllegalStateException(parseError(it), it) }

    suspend fun updateBusinessLogoOnly(
        businessId: String,
        logoUrl: String
    ): Result<Unit> = runCatching {
        val cleanUrl = logoUrl.trim()
        if (cleanUrl.isBlank()) throw IllegalStateException("Logo URL is empty.")
        rest.updateBusiness("eq.$businessId", mapOf("logo_url" to cleanUrl)).ensureSuccess()
        Unit
    }.recoverCatching { throw IllegalStateException(parseError(it), it) }

    suspend fun updateUserProfile(
        userId: String,
        fullName: String,
        rawPhone: String,
        avatarUrl: String? = null
    ): Result<Unit> = runCatching {
        val trimmedName = fullName.trim()
        if (trimmedName.isBlank()) throw IllegalStateException("Account name is required.")

        val trimmedRawPhone = rawPhone.trim()
        val normalizedPhone = if (trimmedRawPhone.isNotBlank()) {
            val norm = PhoneUtils.normalize(trimmedRawPhone)
            if (!PhoneUtils.isValid(norm)) {
                throw IllegalStateException("Enter a valid phone number (e.g. 017XXXXXXXX).")
            }
            norm
        } else {
            ""
        }

        val currentPrefs = prefs.current()
        val currentNormalized = PhoneUtils.normalize(currentPrefs.phone)
        if (normalizedPhone.isNotBlank() && normalizedPhone != currentNormalized) {
            val existingProfilePhone = rest.getProfiles(idFilter = "eq.$userId")
                .firstOrNull()
                ?.mobileNumber
                ?.let { PhoneUtils.normalize(it) }
                .orEmpty()
            if (normalizedPhone != existingProfilePhone) {
                val available = runCatching {
                    rest.checkPhoneAvailable(mapOf("p_phone" to normalizedPhone))
                }.getOrDefault(true)
                if (!available) {
                    throw IllegalStateException("An account with this phone number already exists.")
                }
            }
        }

        val patch = mutableMapOf<String, Any?>(
            "full_name" to trimmedName
        )
        if (normalizedPhone.isNotBlank()) {
            patch["mobile_number"] = normalizedPhone
        }
        if (!avatarUrl.isNullOrBlank()) {
            patch["avatar_url"] = avatarUrl.trim()
        }
        rest.updateProfile("eq.$userId", patch).ensureSuccess()
        if (normalizedPhone.isNotBlank() && currentPrefs.userId == userId) {
            prefs.saveSession(
                accessToken = currentPrefs.accessToken,
                refreshToken = currentPrefs.refreshToken,
                userId = userId,
                phone = normalizedPhone
            )
        }
        Unit
    }.recoverCatching { throw IllegalStateException(parseError(it), it) }

    suspend fun approveWebQrLogin(
        rawQrContent: String,
        businessId: String?
    ): Result<String> = runCatching {
        if (!SupabaseConfig.isConfigured) {
            throw IllegalStateException("Supabase configuration is missing.")
        }
        val parsed = QrLoginPayloadParser.parse(rawQrContent)
            ?: throw IllegalStateException("Invalid web login QR code. Please scan the QR code shown on the web login page.")

        client.ensureValidAccessToken()
        val session = prefs.current()
        if (session.accessToken.isBlank() || session.userId.isBlank()) {
            throw IllegalStateException("Session expired. Please sign in again.")
        }

        val deviceLabel = "HisabNexa Android (${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL})".take(80)
        val validBusinessId = businessId?.trim()?.takeIf { it.isNotBlank() }
        val rpcBody = mutableMapOf<String, Any?>(
            "p_session_token" to parsed.token,
            "p_access_token" to session.accessToken,
            "p_refresh_token" to session.refreshToken,
            "p_device_info" to deviceLabel
        ).apply {
            if (validBusinessId != null) {
                put("p_business_id", validBusinessId)
            }
        }

        var rpcErrorMsg: String? = null
        val rpcSuccess = try {
            rest.approveQrLoginSession(rpcBody)
            true
        } catch (e: Exception) {
            rpcErrorMsg = parseError(e)
            false
        }

        if (!rpcSuccess) {
            val errMsg = rpcErrorMsg.orEmpty()
            val shouldTryRestFallback = errMsg.contains("PGRST202", ignoreCase = true) ||
                errMsg.contains("PGRST203", ignoreCase = true) ||
                errMsg.contains("approve_qr_login_session", ignoreCase = true) ||
                errMsg.contains("could not find the function", ignoreCase = true) ||
                errMsg.contains("not found or expired", ignoreCase = true) ||
                errMsg.contains("22P02", ignoreCase = true) ||
                errMsg.contains("(400)", ignoreCase = true) ||
                errMsg.contains("(404)", ignoreCase = true)

            if (!shouldTryRestFallback) {
                throw IllegalStateException(errMsg.ifBlank { "Web QR login failed" })
            }

            val fullPatch = mutableMapOf<String, Any?>(
                "status" to "authenticated",
                "user_id" to session.userId,
                "access_token" to session.accessToken,
                "refresh_token" to session.refreshToken,
                "device_info" to deviceLabel,
                "authenticated_at" to DateUtils.toEntryTimestampIso(DateUtils.todayKey())
            )
            if (validBusinessId != null) {
                fullPatch["business_id"] = validBusinessId
            }
            val minimalPatch = mutableMapOf<String, Any?>(
                "status" to "authenticated",
                "user_id" to session.userId,
                "access_token" to session.accessToken,
                "refresh_token" to session.refreshToken
            )

            suspend fun tryPatchWithFallback(byId: Boolean): List<Map<String, Any?>> {
                val filter = "eq.${parsed.token}"
                val resp = if (byId) {
                    rest.updateQrLoginSessionById(filter, fullPatch)
                } else {
                    rest.updateQrLoginSessionByToken(filter, fullPatch)
                }
                if (resp.isSuccessful) return resp.body().orEmpty()
                val firstErr = parseError(HttpException(resp))
                if (firstErr.contains("PGRST204", ignoreCase = true) || firstErr.contains("column", ignoreCase = true)) {
                    val minResp = if (byId) {
                        rest.updateQrLoginSessionById(filter, minimalPatch)
                    } else {
                        rest.updateQrLoginSessionByToken(filter, minimalPatch)
                    }
                    if (minResp.isSuccessful) return minResp.body().orEmpty()
                    throw IllegalStateException(parseError(HttpException(minResp)))
                }
                throw IllegalStateException(firstErr)
            }

            val isUuidToken = parsed.token.matches(
                Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
            )
            var updatedRows = tryPatchWithFallback(byId = false)
            if (updatedRows.isEmpty() && isUuidToken) {
                updatedRows = tryPatchWithFallback(byId = true)
            }

            if (updatedRows.isEmpty()) {
                // Upsert row if web generated token client-side without pre-inserting a pending row
                val upsertBody = fullPatch.toMutableMap().apply {
                    put("session_token", parsed.token)
                    if (isUuidToken) put("id", parsed.token)
                }
                val upsertResp = rest.upsertQrLoginSession(upsertBody)
                if (upsertResp.isSuccessful) {
                    updatedRows = upsertResp.body().orEmpty()
                } else {
                    val upsertErr = parseError(HttpException(upsertResp))
                    if (upsertErr.contains("PGRST204", ignoreCase = true) || upsertErr.contains("column", ignoreCase = true)) {
                        val minUpsertBody = minimalPatch.toMutableMap().apply {
                            put("session_token", parsed.token)
                            if (isUuidToken) put("id", parsed.token)
                        }
                        val minUpsertResp = rest.upsertQrLoginSession(minUpsertBody)
                        if (minUpsertResp.isSuccessful) {
                            updatedRows = minUpsertResp.body().orEmpty()
                        } else {
                            throw IllegalStateException(parseError(HttpException(minUpsertResp)))
                        }
                    } else {
                        throw IllegalStateException(upsertErr.ifBlank { errMsg })
                    }
                }
            }

            if (updatedRows.isEmpty()) {
                throw IllegalStateException(errMsg.ifBlank { "QR login session not found or expired." })
            }
        }
        parsed.token
    }.recoverCatching { throw IllegalStateException(parseError(it), it) }

    suspend fun getBusinessMembers(businessId: String): List<BusinessMemberDto> =
        rest.getBusinessMembers("eq.$businessId")

    suspend fun updateMemberRoleAndPermissions(memberId: String, roleId: String, perms: Map<String, Boolean>): Result<Unit> = runCatching {
        rest.updateBusinessMember("eq.$memberId", mapOf("role_id" to roleId, "custom_permissions" to perms)).ensureSuccess()
        Unit
    }.recoverCatching { throw IllegalStateException(parseError(it), it) }

    suspend fun createSalesmanAccount(
        businessId: String,
        fullName: String,
        rawPhone: String,
        password: String,
        customPermissions: Map<String, Boolean> = SalesmanPermissions.defaultSalesmanMap()
    ): Result<Unit> = runCatching {
        val trimmedName = fullName.trim()
        if (trimmedName.isBlank()) throw IllegalStateException("Salesman name is required.")
        val phone = PhoneUtils.normalize(rawPhone)
        if (!PhoneUtils.isValid(phone)) throw IllegalStateException("Enter a valid phone number (01XXXXXXXXX).")
        if (password.length < 6) throw IllegalStateException("Password must be at least 6 characters.")

        val available = runCatching { rest.checkPhoneAvailable(mapOf("p_phone" to phone)) }.getOrDefault(true)
        if (!available) {
            throw IllegalStateException("An account with this phone number already exists.")
        }

        // Preferred path: atomic zero-email RPC (bypasses Supabase Auth /signup email rate limits)
        val rpcSalesmanResult = runCatching {
            rest.createSalesmanAccountNoEmail(
                mapOf(
                    "p_business_id" to businessId,
                    "p_full_name" to trimmedName,
                    "p_phone" to phone,
                    "p_password" to password,
                    "p_custom_permissions" to customPermissions
                )
            )
        }
        if (rpcSalesmanResult.isSuccess) {
            return@runCatching Unit
        } else {
            val rpcErr = rpcSalesmanResult.exceptionOrNull()!!
            if (!isMissingRpcError(rpcErr)) {
                throw IllegalStateException(parseError(rpcErr), rpcErr)
            }
        }

        val syntheticId = PhoneUtils.syntheticAuthIdentifier(phone)
        val resp = client.anonAuthApi.signUp(
            AuthSignUpRequest(
                email = syntheticId,
                password = password,
                data = mapOf("full_name" to trimmedName, "mobile_number" to phone)
            )
        )
        if (!resp.isSuccessful) {
            val errRaw = resp.errorBody()?.string().orEmpty()
            if (errRaw.contains("already registered", ignoreCase = true) || errRaw.contains("already exists", ignoreCase = true)) {
                throw IllegalStateException("An account with this phone number already exists.")
            }
            throw IllegalStateException(sanitizeServerErrorBody(errRaw, resp.code(), "Failed to register salesman account"))
        }
        val uid = resp.body()?.user?.id ?: throw IllegalStateException("Could not retrieve new salesman user ID.")

        var createdMemberId: String? = null
        try {
            val rpcRes = rest.addSalesmanMember(
                mapOf(
                    "p_business_id" to businessId,
                    "p_user_id" to uid,
                    "p_full_name" to trimmedName,
                    "p_phone" to phone
                )
            )
            createdMemberId = rpcRes["member_id"]?.toString()?.takeIf { it.isNotBlank() }
        } catch (e: Exception) {
            val parsed = parseError(e)
            if (parsed.contains("PGRST202", ignoreCase = true) || parsed.contains("function", ignoreCase = true)) {
                val inserted = rest.addBusinessMember(
                    mapOf(
                        "business_id" to businessId,
                        "user_id" to uid,
                        "role_id" to "sales_staff",
                        "staff_name" to trimmedName,
                        "staff_phone" to phone,
                        "custom_permissions" to customPermissions,
                        "is_active" to true
                    )
                )
                createdMemberId = inserted.firstOrNull()?.id
            } else {
                throw e
            }
        }
        // Always persist the exact custom_permissions map right after creation so both old & new RPCs stay 100% synced
        if (!createdMemberId.isNullOrBlank()) {
            runCatching {
                rest.updateBusinessMember(
                    "eq.$createdMemberId",
                    mapOf(
                        "role_id" to "sales_staff",
                        "custom_permissions" to customPermissions
                    )
                ).ensureSuccess()
            }
        } else {
            runCatching {
                val members = rest.getBusinessMembers("eq.$businessId")
                members.firstOrNull { it.userId == uid }?.let { m ->
                    rest.updateBusinessMember(
                        "eq.${m.id}",
                        mapOf(
                            "role_id" to "sales_staff",
                            "custom_permissions" to customPermissions
                        )
                    ).ensureSuccess()
                }
            }
        }
        Unit
    }.recoverCatching { throw IllegalStateException(parseError(it), it) }

    suspend fun removeSalesmanMember(businessId: String, memberId: String): Result<Unit> = runCatching {
        try {
            rest.removeBusinessMember(mapOf("p_business_id" to businessId, "p_member_id" to memberId))
        } catch (e: Exception) {
            val parsed = parseError(e)
            if (parsed.contains("PGRST202", ignoreCase = true) || parsed.contains("function", ignoreCase = true)) {
                rest.deleteBusinessMember("eq.$memberId").ensureSuccess()
            } else {
                throw e
            }
        }
        Unit
    }.recoverCatching { throw IllegalStateException(parseError(it), it) }

    suspend fun uploadImageToStorage(context: Context, bucket: String, uri: Uri): Result<String> = runCatching {
        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: throw IllegalStateException("Cannot read image file")
        val mime = context.contentResolver.getType(uri) ?: "image/jpeg"
        val ext = if (mime.contains("png")) "png" else "jpg"
        val path = "${prefs.current().userId}/${UUID.randomUUID()}.$ext"
        val body = bytes.toRequestBody(mime.toMediaTypeOrNull())
        val resp = rest.uploadObject(bucket, path, mime, "true", body)
        if (!resp.isSuccessful) throw IllegalStateException("Upload failed (${resp.code()})")
        client.publicStorageUrl(bucket, path)
    }.recoverCatching { throw IllegalStateException(parseError(it), it) }

    suspend fun uploadFileToStorage(bucket: String, filePath: String): Result<String> = runCatching {
        val file = java.io.File(filePath)
        if (!file.exists()) throw IllegalStateException("Local cached file not found")
        val bytes = file.readBytes()
        val mime = when (file.extension.lowercase()) {
            "png" -> "image/png"
            "webp" -> "image/webp"
            else -> "image/jpeg"
        }
        val ext = when (mime) {
            "image/png" -> "png"
            "image/webp" -> "webp"
            else -> "jpg"
        }
        val uidPrefix = prefs.current().userId.ifBlank { "shared" }
        val path = "$uidPrefix/${UUID.randomUUID()}.$ext"
        val body = bytes.toRequestBody(mime.toMediaTypeOrNull())
        val resp = rest.uploadObject(bucket, path, mime, "true", body)
        if (!resp.isSuccessful) throw IllegalStateException("Upload failed (${resp.code()})")
        client.publicStorageUrl(bucket, path)
    }.recoverCatching { throw IllegalStateException(parseError(it), it) }

    /**
     * Uploads business logo to `business-assets` first (shared with Web),
     * falling back to `product-images` if the bucket rejects the upload.
     */
    suspend fun uploadBusinessLogo(filePath: String): Result<String> {
        val primary = uploadFileToStorage("business-assets", filePath)
        if (primary.isSuccess) return primary
        return uploadFileToStorage("product-images", filePath)
    }

    private data class BucketCandidate(
        val name: String,
        val preferredMime: String,
        val sizeLimitBytes: Long?
    )

    private fun isPayloadTooLargeError(httpCode: Int, body: String): Boolean {
        if (httpCode == 413) return true
        val lower = body.lowercase(Locale.US)
        return lower.contains("\"statuscode\":\"413\"") ||
            lower.contains("entitytoolarge") ||
            lower.contains("payload too large") ||
            lower.contains("exceeded the maximum allowed size") ||
            lower.contains("file size limit")
    }

    private fun isBucketNotFoundError(body: String): Boolean {
        val lower = body.lowercase(Locale.US)
        return lower.contains("bucket not found") || lower.contains("no such bucket")
    }

    private fun isMimeRejectedError(httpCode: Int, body: String): Boolean {
        if (httpCode == 415) return true
        val lower = body.lowercase(Locale.US)
        return lower.contains("mime type") && (lower.contains("not supported") || lower.contains("not allowed"))
    }

    private fun formatSizeMb(bytes: Long): String {
        val mb = bytes / (1024.0 * 1024.0)
        return String.format(Locale.US, "%.1f MB", mb)
    }

    /**
     * Streams a validated APK file from disk into Supabase Storage with a fast bucket
     * pre-flight check so missing/undersized buckets fail immediately without wasted retries.
     */
    suspend fun uploadApkFile(
        context: Context,
        uri: Uri,
        displayName: String,
        sizeBytesHint: Long,
        onProgress: (Float, Long, Long) -> Unit = { _, _, _ -> }
    ): Result<ApkReleaseInfo> = runCatching {
        val cleanName = displayName.trim().ifBlank { "HisabNexa.apk" }
        if (!cleanName.lowercase(Locale.US).endsWith(".apk")) {
            throw IllegalArgumentException("শুধুমাত্র .apk ফাইল নির্বাচন করুন।")
        }
        val maxAppBytes = 250L * 1024L * 1024L
        if (sizeBytesHint > maxAppBytes) {
            throw IllegalArgumentException("APK ফাইলের সাইজ সর্বোচ্চ 250 MB হতে পারবে।")
        }

        val tempFile = File(context.cacheDir, "apk_upload_${System.currentTimeMillis()}.apk")
        try {
            var copiedBytes = 0L
            context.contentResolver.openInputStream(uri)?.use { input ->
                tempFile.outputStream().use { output ->
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        copiedBytes += read
                        if (copiedBytes > maxAppBytes) {
                            throw IllegalArgumentException("APK ফাইলের সাইজ সর্বোচ্চ 250 MB হতে পারবে।")
                        }
                        output.write(buffer, 0, read)
                    }
                    output.flush()
                }
            } ?: throw IllegalStateException("নির্বাচিত APK ফাইল পড়া যায়নি।")

            if (copiedBytes <= 0L) {
                throw IllegalArgumentException("APK ফাইলটি খালি।")
            }

            // Verify ZIP/APK magic bytes ("PK") so non-APK files renamed to .apk are rejected
            val header = ByteArray(2)
            val headerRead = tempFile.inputStream().use { it.read(header) }
            if (headerRead < 2 || header[0] != 0x50.toByte() || header[1] != 0x4B.toByte()) {
                throw IllegalArgumentException("এটি একটি বৈধ Android APK ফাইল নয়।")
            }

            val preferredOrder = listOf("app-releases", "business-assets", "product-images")
            val discoveredBuckets = runCatching {
                val resp = rest.listStorageBuckets()
                if (resp.isSuccessful) resp.body().orEmpty() else emptyList()
            }.getOrDefault(emptyList())

            var maxKnownLimit: Long? = null
            var skippedBySize = 0
            val candidates: List<BucketCandidate> = if (discoveredBuckets.isNotEmpty()) {
                val byId = discoveredBuckets.associateBy { (it["id"] ?: it["name"])?.toString().orEmpty() }
                preferredOrder.mapNotNull { id ->
                    val meta = byId[id] ?: return@mapNotNull null
                    val rawLimit = meta["file_size_limit"]
                    val limitBytes = when (rawLimit) {
                        is Number -> rawLimit.toLong().takeIf { it > 0L }
                        is String -> rawLimit.toLongOrNull()?.takeIf { it > 0L }
                        else -> null
                    }
                    if (limitBytes != null) {
                        if (maxKnownLimit == null || limitBytes > maxKnownLimit!!) {
                            maxKnownLimit = limitBytes
                        }
                        if (copiedBytes > limitBytes) {
                            skippedBySize++
                            return@mapNotNull null
                        }
                    }
                    @Suppress("UNCHECKED_CAST")
                    val allowedMimes = (meta["allowed_mime_types"] as? List<*>)
                        ?.mapNotNull { it?.toString()?.lowercase(Locale.US) }
                        ?.takeIf { it.isNotEmpty() }
                    val mime = when {
                        allowedMimes == null -> "application/vnd.android.package-archive"
                        allowedMimes.contains("application/vnd.android.package-archive") -> "application/vnd.android.package-archive"
                        allowedMimes.contains("application/octet-stream") -> "application/octet-stream"
                        allowedMimes.contains("*/*") -> "application/vnd.android.package-archive"
                        else -> return@mapNotNull null
                    }
                    BucketCandidate(name = id, preferredMime = mime, sizeLimitBytes = limitBytes)
                }
            } else {
                // Bucket listing blocked by RLS: try once per bucket with smart 413/404 short-circuiting
                preferredOrder.map {
                    BucketCandidate(
                        name = it,
                        preferredMime = "application/vnd.android.package-archive",
                        sizeLimitBytes = null
                    )
                }
            }

            if (candidates.isEmpty()) {
                if (skippedBySize > 0 && maxKnownLimit != null) {
                    throw IllegalStateException(
                        "এই APK ফাইলটির সাইজ ${formatSizeMb(copiedBytes)}, কিন্তু Supabase বাকেটের সর্বোচ্চ সীমা ${formatSizeMb(maxKnownLimit!!)}। " +
                            "Supabase Dashboard → Storage থেকে “app-releases” বাকেটের File size limit বাড়ান অথবা নিচে সরাসরি ডাউনলোড লিংক (URL) দিন।"
                    )
                }
                throw IllegalStateException(
                    "Supabase-এ APK আপলোডের জন্য উপযুক্ত বাকেট পাওয়া যায়নি। “app-releases” নামে একটি Public বাকেট তৈরি করুন অথবা নিচে সরাসরি ডাউনলোড লিংক দিন।"
                )
            }

            val storagePath = "apk/hisabnexa-${System.currentTimeMillis()}.apk"
            var lastError: String? = null
            var hitTooLarge = false
            var uploadedBucket: String? = null

            outer@ for (candidate in candidates) {
                val mimesToTry = if (candidate.preferredMime == "application/vnd.android.package-archive") {
                    listOf("application/vnd.android.package-archive", "application/octet-stream")
                } else {
                    listOf(candidate.preferredMime)
                }

                for ((mimeIndex, mime) in mimesToTry.withIndex()) {
                    onProgress(0f, 0L, copiedBytes)
                    val requestBody = streamingFileRequestBody(tempFile, mime, copiedBytes, onProgress)
                    val resp = client.storageUploadApi.uploadObject(
                        bucket = candidate.name,
                        path = storagePath,
                        contentType = mime,
                        upsert = "true",
                        body = requestBody
                    )
                    if (resp.isSuccessful) {
                        uploadedBucket = candidate.name
                        break@outer
                    }

                    val errText = runCatching { resp.errorBody()?.string().orEmpty() }.getOrDefault("")
                    if (isPayloadTooLargeError(resp.code(), errText)) {
                        hitTooLarge = true
                        val limitHint = candidate.sizeLimitBytes?.let { " (বাকেট সীমা: ${formatSizeMb(it)})" }.orEmpty()
                        lastError = "এই APK ফাইলটির সাইজ ${formatSizeMb(copiedBytes)}$limitHint — এটি Supabase স্টোরেজের সর্বোচ্চ সীমার চেয়ে বড়।"
                        // Never retry the same bucket with another MIME on 413
                        break
                    }
                    if (isBucketNotFoundError(errText)) {
                        lastError = "বাকেট পাওয়া যায়নি (${candidate.name})"
                        break
                    }
                    lastError = "HTTP ${resp.code()}: ${sanitizeServerErrorBody(errText, resp.code(), "Upload failed")}"
                    // Only retry alternate MIME when server specifically rejected the MIME type
                    if (!isMimeRejectedError(resp.code(), errText) || mimeIndex == mimesToTry.lastIndex) {
                        break
                    }
                }
            }

            val finalBucket = uploadedBucket ?: if (hitTooLarge) {
                throw IllegalStateException(
                    "APK ফাইলটি (${formatSizeMb(copiedBytes)}) Supabase স্টোরেজের সর্বোচ্চ সীমার চেয়ে বড়। " +
                        "সমাধান: Supabase Dashboard → Storage থেকে “app-releases” বাকেটের File size limit বাড়িয়ে দিন, অথবা নিচের “সরাসরি ডাউনলোড লিংক” অপশনে লিংক দিন।"
                )
            } else {
                throw IllegalStateException(lastError ?: "APK আপলোড ব্যর্থ হয়েছে। Supabase স্টোরেজ বাকেট চেক করুন।")
            }

            val isoNow = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }.format(Date())
            onProgress(1f, copiedBytes, copiedBytes)
            ApkReleaseInfo(
                downloadUrl = client.publicStorageUrl(finalBucket, storagePath),
                releaseNotes = "",
                fileName = cleanName,
                fileSizeBytes = copiedBytes,
                updatedAt = isoNow,
                bucket = finalBucket,
                storagePath = storagePath
            )
        } finally {
            runCatching { if (tempFile.exists()) tempFile.delete() }
        }
    }.recoverCatching { throw IllegalStateException(parseError(it), it) }

    suspend fun saveExternalApkLink(
        downloadUrl: String,
        releaseNotes: String,
        fileName: String
    ): Result<ApkReleaseInfo> = runCatching {
        val cleanUrl = downloadUrl.trim()
        val parsed = runCatching { Uri.parse(cleanUrl) }.getOrNull()
        val scheme = parsed?.scheme?.lowercase(Locale.US).orEmpty()
        if (parsed == null || (scheme != "https" && scheme != "http") || parsed.host.isNullOrBlank()) {
            throw IllegalArgumentException("সঠিক একটি https:// ডাউনলোড লিংক দিন।")
        }
        val cleanName = fileName.trim().ifBlank {
            parsed.lastPathSegment?.takeIf { it.isNotBlank() } ?: "HisabNexa.apk"
        }
        val isoNow = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date())
        val info = ApkReleaseInfo(
            downloadUrl = cleanUrl,
            releaseNotes = releaseNotes.trim(),
            fileName = cleanName,
            fileSizeBytes = 0L,
            updatedAt = isoNow,
            bucket = "",
            storagePath = ""
        )
        saveApkReleaseMetadata(info).getOrThrow()
    }.recoverCatching { throw IllegalStateException(parseError(it), it) }

    private fun streamingFileRequestBody(
        file: File,
        mime: String,
        totalBytes: Long,
        onProgress: (Float, Long, Long) -> Unit
    ): RequestBody = object : RequestBody() {
        override fun contentType(): MediaType? = mime.toMediaTypeOrNull()
        override fun contentLength(): Long = totalBytes
        override fun writeTo(sink: BufferedSink) {
            file.inputStream().use { input ->
                val buffer = ByteArray(128 * 1024)
                var sent = 0L
                var lastReportMs = 0L
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    sink.write(buffer, 0, read)
                    sent += read
                    val now = System.currentTimeMillis()
                    if (totalBytes > 0L && (now - lastReportMs >= 80L || sent == totalBytes)) {
                        lastReportMs = now
                        onProgress((sent.toFloat() / totalBytes.toFloat()).coerceIn(0f, 0.99f), sent, totalBytes)
                    }
                }
            }
        }
    }

    suspend fun deleteStorageObject(bucket: String, storagePath: String): Result<Unit> = runCatching {
        if (bucket.isBlank() || storagePath.isBlank()) return@runCatching
        val resp = rest.deleteObject(bucket.trim(), storagePath.trim().trimStart('/'))
        if (!resp.isSuccessful && resp.code() != 404) {
            throw HttpException(resp)
        }
    }.recoverCatching { throw IllegalStateException(parseError(it), it) }

    suspend fun loadActiveApkRelease(): ApkReleaseInfo? {
        // 1. Prefer app_settings columns if they exist and have a URL
        val settings = runCatching { rest.getAppSettings().firstOrNull() }.getOrNull()
        if (settings != null && !settings.apkDownloadUrl.isNullOrBlank()) {
            return ApkReleaseInfo(
                downloadUrl = settings.apkDownloadUrl.trim(),
                releaseNotes = settings.apkReleaseNotes.orEmpty(),
                fileName = settings.apkFileName.orEmpty().ifBlank { "HisabNexa.apk" },
                fileSizeBytes = settings.apkFileSize ?: 0L,
                updatedAt = settings.apkUpdatedAt.orEmpty(),
                bucket = settings.apkStorageBucket.orEmpty(),
                storagePath = settings.apkStoragePath.orEmpty(),
                sourceTable = "app_settings"
            )
        }
        // 2. Fallback to notifications table record (type = "app_apk_release")
        val notif = runCatching {
            rest.getAllNotificationsAdmin(limit = 150)
                .firstOrNull { it.type == APK_RELEASE_NOTIFICATION_TYPE }
        }.getOrNull() ?: return null
        return parseApkReleaseFromNotification(notif)
    }

    private fun parseApkReleaseFromNotification(notif: NotificationDto): ApkReleaseInfo? {
        return runCatching {
            val json = JSONObject(notif.message)
            val url = json.optString("url").trim()
            if (url.isBlank()) return null
            ApkReleaseInfo(
                downloadUrl = url,
                releaseNotes = json.optString("notes"),
                fileName = json.optString("fileName").ifBlank { notif.title.ifBlank { "HisabNexa.apk" } },
                fileSizeBytes = json.optLong("sizeBytes", 0L),
                updatedAt = json.optString("updatedAt").ifBlank { notif.createdAt.orEmpty() },
                bucket = json.optString("bucket"),
                storagePath = json.optString("path"),
                sourceTable = "notifications"
            )
        }.getOrNull()
    }

    suspend fun saveApkReleaseMetadata(info: ApkReleaseInfo): Result<ApkReleaseInfo> = runCatching {
        val patch = mapOf(
            "apk_download_url" to info.downloadUrl,
            "apk_release_notes" to info.releaseNotes,
            "apk_file_name" to info.fileName,
            "apk_file_size" to info.fileSizeBytes,
            "apk_updated_at" to info.updatedAt,
            "apk_storage_bucket" to info.bucket,
            "apk_storage_path" to info.storagePath
        )
        val settingsResp = runCatching { rest.updateAppSettings(patch = patch) }.getOrNull()
        if (settingsResp != null && settingsResp.isSuccessful) {
            // Keep fallback notification table clean when primary table succeeds
            runCatching { rest.deleteNotificationsByType("eq.$APK_RELEASE_NOTIFICATION_TYPE") }
            return@runCatching info.copy(sourceTable = "app_settings")
        }

        // Fallback when live app_settings table lacks APK columns (HTTP 400 / PGRST204)
        runCatching { rest.deleteNotificationsByType("eq.$APK_RELEASE_NOTIFICATION_TYPE") }
        val payloadJson = JSONObject().apply {
            put("url", info.downloadUrl)
            put("notes", info.releaseNotes)
            put("fileName", info.fileName)
            put("sizeBytes", info.fileSizeBytes)
            put("updatedAt", info.updatedAt)
            put("bucket", info.bucket)
            put("path", info.storagePath)
        }.toString()
        rest.insertNotification(
            mapOf(
                "type" to APK_RELEASE_NOTIFICATION_TYPE,
                "title" to info.fileName.ifBlank { "HisabNexa.apk" },
                "message" to payloadJson,
                "is_read" to true
            )
        )
        info.copy(sourceTable = "notifications")
    }.recoverCatching { throw IllegalStateException(parseError(it), it) }

    suspend fun clearApkReleaseMetadata(existing: ApkReleaseInfo?): Result<Unit> = runCatching {
        if (existing != null && existing.bucket.isNotBlank() && existing.storagePath.isNotBlank()) {
            runCatching { deleteStorageObject(existing.bucket, existing.storagePath) }
        }
        val clearPatch = mapOf<String, Any?>(
            "apk_download_url" to null,
            "apk_release_notes" to null,
            "apk_file_name" to null,
            "apk_file_size" to null,
            "apk_updated_at" to null,
            "apk_storage_bucket" to null,
            "apk_storage_path" to null
        )
        runCatching { rest.updateAppSettings(patch = clearPatch) }
        val delResp = rest.deleteNotificationsByType("eq.$APK_RELEASE_NOTIFICATION_TYPE")
        if (!delResp.isSuccessful && delResp.code() != 404) {
            throw HttpException(delResp)
        }
    }.recoverCatching { throw IllegalStateException(parseError(it), it) }

    companion object {
        const val SYSTEM_MANUAL_SALE_SKU = "HN-MANUAL-SALE"
        const val APK_RELEASE_NOTIFICATION_TYPE = "app_apk_release"
    }
}
