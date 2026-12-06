package com.example.data.remote

import android.content.Context
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKeys
import com.example.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.TimeUnit

data class GoogleAuthResult(
    val success: Boolean,
    val errorMessage: String? = null
)

data class HouseholdMembershipResult(
    val requestSucceeded: Boolean,
    val householdId: String? = null
)

class SupabaseAuthRepository(
    private val context: Context,
    private val okHttpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()
) {
    private val supabaseUrl: String
        get() {
            val fromConfig = try {
                val field = BuildConfig::class.java.getField("SUPABASE_URL")
                val url = field.get(null) as? String ?: ""
                url.trimEnd('/')
            } catch (_: Exception) {
                ""
            }
            return if (fromConfig.isNotBlank() && !fromConfig.contains("placeholder")) {
                fromConfig
            } else {
                DEFAULT_SUPABASE_URL
            }
        }

    private val supabaseAnonKey: String
        get() {
            val fromConfig = try {
                val field = BuildConfig::class.java.getField("SUPABASE_ANON_KEY")
                field.get(null) as? String ?: ""
            } catch (_: Exception) {
                ""
            }
            return if (fromConfig.isNotBlank() && !fromConfig.contains("placeholder")) {
                fromConfig
            } else {
                DEFAULT_SUPABASE_ANON_KEY
            }
        }

    private val masterKeyAlias = try {
        MasterKeys.getOrCreate(MasterKeys.AES256_GCM_SPEC)
    } catch (_: Exception) {
        "mizan_master_key"
    }

    private val encryptedPrefs = try {
        EncryptedSharedPreferences.create(
            "mizan_secure_auth_prefs",
            masterKeyAlias,
            context,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    } catch (_: Exception) {
        context.getSharedPreferences("mizan_fallback_auth_prefs", Context.MODE_PRIVATE)
    }

    fun getAccessToken(): String? {
        return encryptedPrefs.getString(KEY_ACCESS_TOKEN, null)
    }

    fun getRefreshToken(): String? {
        return encryptedPrefs.getString(KEY_REFRESH_TOKEN, null)
    }

    fun getExpiresAt(): Long {
        return encryptedPrefs.getLong(KEY_EXPIRES_AT, 0L)
    }

    fun getUserId(): String? {
        return encryptedPrefs.getString(KEY_USER_ID, null)
    }

    fun getUserEmail(): String? {
        return encryptedPrefs.getString(KEY_USER_EMAIL, null)
    }

    fun getUserDisplayName(): String? {
        return encryptedPrefs.getString(KEY_USER_NAME, null)
    }

    fun getUserPhotoUrl(): String? {
        return encryptedPrefs.getString(KEY_USER_PHOTO, null)
    }

    fun isSessionExpired(bufferSeconds: Long = 60L): Boolean {
        val expiresAt = getExpiresAt()
        if (expiresAt <= 0L) return true
        val currentTime = System.currentTimeMillis()
        return currentTime >= (expiresAt - (bufferSeconds * 1000L))
    }

    fun hasValidSession(): Boolean {
        val token = getAccessToken()
        val userId = getUserId()
        return !token.isNullOrBlank() && !userId.isNullOrBlank()
    }

    fun saveSession(
        accessToken: String,
        refreshToken: String?,
        userId: String,
        email: String?,
        displayName: String? = null,
        photoUrl: String? = null,
        expiresInSeconds: Long = 3600L
    ) {
        val expiresAt = System.currentTimeMillis() + (expiresInSeconds * 1000L)
        encryptedPrefs.edit()
            .putString(KEY_ACCESS_TOKEN, accessToken)
            .putString(KEY_REFRESH_TOKEN, refreshToken)
            .putLong(KEY_EXPIRES_AT, expiresAt)
            .putString(KEY_USER_ID, userId)
            .putString(KEY_USER_EMAIL, email)
            .putString(KEY_USER_NAME, displayName)
            .putString(KEY_USER_PHOTO, photoUrl)
            .apply()
    }

    suspend fun getValidAccessToken(): String? = withContext(Dispatchers.IO) {
        val currentToken = getAccessToken() ?: return@withContext null
        if (!isSessionExpired()) {
            return@withContext currentToken
        }
        val refreshed = refreshSession()
        if (refreshed) {
            return@withContext getAccessToken()
        }
        return@withContext null
    }

    suspend fun refreshSession(): Boolean = withContext(Dispatchers.IO) {
        val refreshToken = getRefreshToken() ?: return@withContext false
        try {
            val endpoint = "$supabaseUrl/auth/v1/token?grant_type=refresh_token"
            val payload = JSONObject().apply {
                put("refresh_token", refreshToken)
            }

            val request = Request.Builder()
                .url(endpoint)
                .addHeader("apikey", supabaseAnonKey)
                .addHeader("Content-Type", "application/json")
                .post(payload.toString().toRequestBody("application/json".toMediaType()))
                .build()

            val response = okHttpClient.newCall(request).execute()
            val responseBody = response.body?.string().orEmpty()

            if (response.isSuccessful) {
                val json = JSONObject(responseBody)
                val newAccessToken = json.getString("access_token")
                val newRefreshToken = json.optString("refresh_token", refreshToken)
                val expiresIn = json.optLong("expires_in", 3600L)
                val userObj = json.optJSONObject("user")
                val userId = userObj?.optString("id") ?: getUserId() ?: ""
                val email = userObj?.optString("email") ?: getUserEmail()
                val userMeta = userObj?.optJSONObject("user_metadata")
                val name = userMeta?.optString("full_name") ?: userMeta?.optString("name") ?: getUserDisplayName()
                val photo = userMeta?.optString("avatar_url") ?: userMeta?.optString("picture") ?: getUserPhotoUrl()

                saveSession(
                    accessToken = newAccessToken,
                    refreshToken = newRefreshToken,
                    userId = userId,
                    email = email,
                    displayName = name,
                    photoUrl = photo,
                    expiresInSeconds = expiresIn
                )
                Log.d(TAG, "Successfully refreshed Supabase session for user $userId")
                return@withContext true
            } else {
                Log.e(TAG, "Refresh session failed: ${response.code} $responseBody")
                if (response.code in 400..403) {
                    logout()
                }
                return@withContext false
            }
        } catch (e: Exception) {
            Log.e(TAG, "Exception refreshing Supabase session", e)
            return@withContext false
        }
    }

    suspend fun logout() = withContext(Dispatchers.IO) {
        val token = getAccessToken()
        if (token != null) {
            try {
                val endpoint = "$supabaseUrl/auth/v1/logout"
                val request = Request.Builder()
                    .url(endpoint)
                    .addHeader("apikey", supabaseAnonKey)
                    .addHeader("Authorization", "Bearer $token")
                    .post("{}".toRequestBody("application/json".toMediaType()))
                    .build()
                okHttpClient.newCall(request).execute().close()
            } catch (e: Exception) {
                Log.w(TAG, "Supabase remote logout request warning: ${e.message}")
            }
        }
        encryptedPrefs.edit().clear().apply()
    }

    suspend fun signInWithGoogleIdToken(
        idToken: String,
        rawNonce: String? = null,
        displayName: String? = null,
        photoUrl: String? = null
    ): GoogleAuthResult = withContext(Dispatchers.IO) {
        try {
            val endpoint = "$supabaseUrl/auth/v1/token?grant_type=id_token"
            val payload = JSONObject().apply {
                put("provider", "google")
                put("id_token", idToken)
                if (!rawNonce.isNullOrBlank()) {
                    put("nonce", rawNonce)
                }
            }

            val request = Request.Builder()
                .url(endpoint)
                .addHeader("apikey", supabaseAnonKey)
                .addHeader("Content-Type", "application/json")
                .post(payload.toString().toRequestBody("application/json".toMediaType()))
                .build()

            val response = okHttpClient.newCall(request).execute()
            val responseBody = response.body?.string().orEmpty()

            if (response.isSuccessful) {
                val json = JSONObject(responseBody)
                val accessToken = json.getString("access_token")
                val refreshToken = json.optString("refresh_token")
                val expiresIn = json.optLong("expires_in", 3600L)
                val userObj = json.getJSONObject("user")
                val userId = userObj.getString("id")
                val email = userObj.optString("email")
                val userMetadata = userObj.optJSONObject("user_metadata")
                val resolvedName = displayName ?: userMetadata?.optString("full_name") ?: userMetadata?.optString("name")
                val resolvedPhoto = photoUrl ?: userMetadata?.optString("avatar_url") ?: userMetadata?.optString("picture")

                saveSession(
                    accessToken = accessToken,
                    refreshToken = refreshToken,
                    userId = userId,
                    email = email,
                    displayName = resolvedName,
                    photoUrl = resolvedPhoto,
                    expiresInSeconds = expiresIn
                )
                Log.d(TAG, "Successfully signed in Supabase user: $userId")
                return@withContext GoogleAuthResult(success = true)
            } else {
                val safeMessage = mapGoogleAuthError(response.code, responseBody)
                Log.e(TAG, "Google auth error: ${response.code} $responseBody")
                return@withContext GoogleAuthResult(success = false, errorMessage = safeMessage)
            }
        } catch (e: java.net.UnknownHostException) {
            Log.e(TAG, "Supabase host could not be resolved", e)
            return@withContext GoogleAuthResult(false, "تعذر الوصول إلى خادم Mizan، تحقق من اتصال الإنترنت")
        } catch (e: java.io.IOException) {
            Log.e(TAG, "Network error during Google authentication", e)
            return@withContext GoogleAuthResult(false, "تعذر الاتصال بخادم Mizan، حاول مرة أخرى")
        } catch (e: Exception) {
            Log.e(TAG, "Error in signInWithGoogleIdToken", e)
            return@withContext GoogleAuthResult(false, "حدث خطأ أثناء إنشاء جلسة الدخول")
        }
    }

    private fun mapGoogleAuthError(statusCode: Int, responseBody: String): String {
        val normalized = responseBody.lowercase()
        return when {
            "provider" in normalized && "not enabled" in normalized ->
                "تسجيل الدخول بحساب Google غير مفعّل في إعدادات خادم Mizan"
            "audience" in normalized || "client_id" in normalized ->
                "إعداد Google OAuth غير مطابق لتطبيق Mizan (Client ID أو بصمة التطبيق)"
            "nonce" in normalized ->
                "فشل التحقق الأمني لجلسة Google (Nonce غير مطابق)"
            "invalid" in normalized && "token" in normalized ->
                "رفض خادم Mizan رمز Google؛ تحقق من إعداد OAuth"
            statusCode == 401 || statusCode == 403 ->
                "رفض خادم Mizan تسجيل الدخول؛ تحقق من إعدادات Google OAuth"
            else ->
                "فشل خادم Mizan في تسجيل الدخول (HTTP $statusCode)"
        }
    }

    suspend fun fetchHouseholdMembership(): String? =
        fetchHouseholdMembershipResult().householdId

    suspend fun fetchHouseholdMembershipResult(): HouseholdMembershipResult = withContext(Dispatchers.IO) {
        val token = getValidAccessToken() ?: return@withContext HouseholdMembershipResult(false)
        val userId = getUserId() ?: return@withContext HouseholdMembershipResult(false)
        val endpoint = "$supabaseUrl/rest/v1/household_members?user_id=eq.$userId&is_active=eq.true&select=household_id&limit=1"

        repeat(2) { attempt ->
            try {
                val request = Request.Builder()
                    .url(endpoint)
                    .addHeader("apikey", supabaseAnonKey)
                    .addHeader("Authorization", "Bearer $token")
                    .get()
                    .build()

                okHttpClient.newCall(request).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    if (response.isSuccessful) {
                        val array = JSONArray(body)
                        val householdId = if (array.length() > 0) {
                            array.getJSONObject(0).optString("household_id").ifBlank { null }
                        } else null
                        return@withContext HouseholdMembershipResult(true, householdId)
                    }
                    Log.e(TAG, "Error fetching household membership: HTTP ${response.code}")
                }
            } catch (e: Exception) {
                Log.w(TAG, "Membership lookup attempt ${attempt + 1} failed: ${e.message}")
            }
            if (attempt == 0) kotlinx.coroutines.delay(250L)
        }
        HouseholdMembershipResult(false)
    }

    suspend fun acceptInvite(inviteToken: String): Boolean = withContext(Dispatchers.IO) {
        val token = getValidAccessToken() ?: return@withContext false

        try {
            val rpcEndpoint = "$supabaseUrl/rest/v1/rpc/accept_invite"
            val rpcPayload = JSONObject().apply {
                put("p_invite_token", inviteToken)
            }

            val rpcRequest = Request.Builder()
                .url(rpcEndpoint)
                .addHeader("apikey", supabaseAnonKey)
                .addHeader("Authorization", "Bearer $token")
                .addHeader("Content-Type", "application/json")
                .post(rpcPayload.toString().toRequestBody("application/json".toMediaType()))
                .build()

            val rpcResponse = okHttpClient.newCall(rpcRequest).execute()
            return@withContext rpcResponse.use { response ->
                val responseBody = response.body?.string()?.trim().orEmpty()
                if (!response.isSuccessful) {
                    Log.w(TAG, "Invite acceptance RPC failed: HTTP ${response.code}")
                }
                response.isSuccessful && responseBody.equals("true", ignoreCase = true)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error accepting invite", e)
        }
        return@withContext false
    }

    companion object {
        private const val TAG = "SupabaseAuthRepo"
        const val DEFAULT_SUPABASE_URL = "https://nhsprbvlyaxjnxfugwxz.supabase.co"
        const val DEFAULT_SUPABASE_ANON_KEY = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJpc3MiOiJzdXBhYmFzZSIsInJlZiI6Im5oc3ByYnZseWF4am54ZnVnd3h6Iiwicm9sZSI6ImFub24iLCJpYXQiOjE3OTY1NzkwMzEsImV4cCI6MjExMjE1NTAzMX0.IXURT5Q7F7zMnxhcAQcgBrx2iJGvFbTim183WSqZb7c"

        private const val KEY_ACCESS_TOKEN = "supabase_access_token"
        private const val KEY_REFRESH_TOKEN = "supabase_refresh_token"
        private const val KEY_EXPIRES_AT = "supabase_expires_at"
        private const val KEY_USER_ID = "supabase_user_id"
        private const val KEY_USER_EMAIL = "supabase_user_email"
        private const val KEY_USER_NAME = "supabase_user_name"
        private const val KEY_USER_PHOTO = "supabase_user_photo"

        /**
         * Generates a cryptographic nonce pair: (rawNonce, sha256HashedNonce).
         * - hashedNonce is passed to Google Credential Manager (GetGoogleIdOption)
         * - rawNonce is passed to Supabase Auth (signInWithIdToken / token?grant_type=id_token)
         * Supabase will calculate SHA256(rawNonce) and compare it against the nonce claim in the ID token.
         */
        fun generateCryptoNonce(): Pair<String, String> {
            val randomBytes = ByteArray(32)
            SecureRandom().nextBytes(randomBytes)
            val rawNonce = randomBytes.joinToString("") { "%02x".format(it) }

            val md = MessageDigest.getInstance("SHA-256")
            val digest = md.digest(rawNonce.toByteArray(Charsets.UTF_8))
            val hashedNonce = digest.joinToString("") { "%02x".format(it) }

            return Pair(rawNonce, hashedNonce)
        }
    }
}
