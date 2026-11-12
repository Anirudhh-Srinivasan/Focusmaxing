package com.topdawg.focusmaxxing.data

import android.content.Context
import com.topdawg.focusmaxxing.BuildConfig
import com.topdawg.focusmaxxing.solo.ai.*
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.tasks.await

class AppContainer(context: Context) {
    val applicationContext: Context = context.applicationContext
    val demoMode = BuildConfig.DEBUG && BuildConfig.DEMO_MODE
    var configurationError: String? = null; private set
    lateinit var auth: AuthRepository; private set
    lateinit var users: UserRepository; private set
    lateinit var rooms: RoomRepository; private set
    lateinit var friends: FriendRepository; private set
    lateinit var solo: SoloRepository; private set
    lateinit var recallAi: RecallAiService; private set
    var ranked: RankedBackend? = null; private set

    init {
        val hasFirebase = context.resources.getIdentifier("google_app_id", "string", context.packageName) != 0
        configurationError = appConfigurationError(BuildConfig.DEBUG, BuildConfig.DEMO_MODE, hasFirebase, BuildConfig.BACKEND_URL, BuildConfig.DEVELOPMENT_MODE)
        if (configurationError == null) {
            if (demoMode) {
                val fake = FakeRepositories()
                auth = fake; users = fake; rooms = fake; friends = fake; solo = fake
                recallAi = FakeRecallAiService()
            } else {
                try {
                val firebaseAuth = FirebaseAuth.getInstance()
                val db = FirebaseFirestore.getInstance()
                val authRepo = FirebaseAuthRepository(firebaseAuth)
                val backend = BackendRecallAiService(AuthenticatedBackendTransport(BuildConfig.BACKEND_URL,
                    { authRepo.currentUserId }, { firebaseAuth.currentUser?.getIdToken(false)?.await()?.token }))
                auth = authRepo; users = FirebaseUserRepository(db)
                rooms = FirebaseRoomRepository(db, authRepo, users)
                friends = FirebaseFriendRepository(db, authRepo, users)
                solo = FirebaseSoloRepository(db, backend, authRepo)
                recallAi = backend; ranked = backend
                } catch (_: Exception) {
                    configurationError = "Firebase could not initialize. This build needs a valid Firebase application configuration."
                }
            }
        }
    }
}

internal fun appConfigurationError(debug: Boolean, demoRequested: Boolean, hasFirebase: Boolean, backendUrl: String, development: Boolean): String? {
    val demo = debug && demoRequested
    return when {
        demo && hasFirebase -> "Demo mode cannot use a real Firebase project. Disable FOCUSMAXXING_DEMO_MODE."
        !demo && !hasFirebase -> "This build is missing its Firebase configuration."
        !demo && backendUrl.isBlank() -> "This build is missing FOCUSMAXXING_BACKEND_URL."
        !demo && !validBackendUrl(backendUrl, debug && development) -> "This build requires an HTTPS study service URL."
        else -> null
    }
}

internal fun validBackendUrl(value: String, development: Boolean): Boolean = runCatching {
    val uri = java.net.URI(value)
    val local = uri.host in listOf("localhost", "127.0.0.1", "10.0.2.2", "::1", "[::1]")
    (uri.scheme == "https" || (development && uri.scheme == "http" && local)) &&
        !uri.host.isNullOrBlank() && uri.userInfo == null && uri.query == null && uri.fragment == null
}.getOrDefault(false)
