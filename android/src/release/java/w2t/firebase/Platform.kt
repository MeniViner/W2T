package w2t.firebase

import android.app.Activity
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.NoCredentialException
import androidx.credentials.GetCredentialRequest
import androidx.credentials.CustomCredential
import com.drdisagree.teledrive.R
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.firestore.Blob
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreSettings
import com.google.firebase.firestore.MemoryCacheSettings
import com.google.firebase.firestore.Source
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull

// Per Firestore request, never a deadline for the whole sync or a user credential dialog.
// A timed-out write is unconfirmed. Keep the existing reconciliation path on retry.
private suspend fun <T> com.google.android.gms.tasks.Task<T>.awaitSync(): T =
    (withTimeoutOrNull(45_000L) { Result.success(await()) }
        ?: throw java.io.IOException("Sync request timed out")).getOrThrow()

internal fun googleProvider(): GoogleProvider = AndroidGoogle

private object AndroidGoogle : GoogleProvider {
    val auth by lazy { FirebaseAuth.getInstance() }
    val db by lazy {
        FirebaseFirestore.getInstance().apply {
            firestoreSettings = FirebaseFirestoreSettings.Builder()
                .setLocalCacheSettings(MemoryCacheSettings.newBuilder().build()).build()
        }
    }
    override fun signedIn(): GoogleStore? = auth.currentUser?.takeIf {
        it.isEmailVerified && it.providerData.any { provider -> provider.providerId == "google.com" }
    }?.let(::UserStore)

    override suspend fun login(activity: Activity): GoogleStore {
        val option = GetSignInWithGoogleOption.Builder(activity.getString(R.string.default_web_client_id)).build()
        val result = try {
            CredentialManager.create(activity).getCredential(activity,
                GetCredentialRequest.Builder().addCredentialOption(option).build())
        } catch (_: GetCredentialCancellationException) {
            throw kotlinx.coroutines.CancellationException("Account chooser dismissed")
        } catch (_: NoCredentialException) {
            throw GoogleAccountUnavailable()
        }
        val credential = result.credential as? CustomCredential ?: error("No Google credential")
        check(credential.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL)
        val token = GoogleIdTokenCredential.createFrom(credential.data).idToken
        auth.signInWithCredential(GoogleAuthProvider.getCredential(token, null)).await()
        return checkNotNull(signedIn())
    }

    override suspend fun logout() {
        auth.signOut()
        CredentialManager.create(FirebaseApp.getInstance().applicationContext)
            .clearCredentialState(ClearCredentialStateRequest())
    }
}

private class UserStore(private val user: FirebaseUser) : GoogleStore {
    private val db get() = AndroidGoogle.db
    private val home get() = db.collection("users").document(user.uid)
    private val objects get() = home.collection("objects")
    private val hint get() = home.collection("preferences").document("telegram")
    private val prefs get() = home.collection("preferences").document("settings")
    override val owner = ownerKey(user.uid)
    override val email get() = user.email.orEmpty()
    override fun active() = AndroidGoogle.auth.currentUser?.uid == user.uid
    private fun checkUser() = check(active())

    override suspend fun previousTelegram(): TelegramHint? {
        checkUser()
        val doc = hint.get(Source.SERVER).awaitSync()
        checkUser()
        if (!doc.exists()) return null
        return TelegramHint(checkNotNull(doc.getString("scope")), doc.getString("name").orEmpty(),
            doc.getString("handle").orEmpty(), doc.getString("last4").orEmpty())
    }

    override suspend fun bindTelegram(hint: TelegramHint) {
        checkUser()
        val ref = this.hint
        val values = mapOf("scope" to hint.scope, "name" to hint.name, "handle" to hint.handle, "last4" to hint.last4)
        db.runTransaction { transaction ->
            val existing = transaction.get(ref)
            checkUser()
            check(!existing.exists() || existing.getString("scope") == hint.scope)
            if (existing.data != values) transaction.set(ref, values)
            true
        }.awaitSync()
        checkUser()
    }

    override suspend fun readerNames(): Map<String, String> {
        checkUser()
        return home.collection("reader").get(Source.SERVER).awaitSync().also { checkUser() }
            .documents.associate { it.id to checkNotNull(it.getString("self")) }
    }

    override suspend fun saveName(id: String, previous: String?, value: String): Boolean {
        require(w2t.archive.archiveConversationId.matches(id) && value.length <= 256)
        return compareAndSet(home.collection("reader").document(id), "self", previous, value)
    }

    override suspend fun settings(): String? {
        checkUser()
        return prefs.get(Source.SERVER).awaitSync().getString("data").also { checkUser() }
    }
    override suspend fun saveSettings(previous: String?, json: String) = compareAndSet(prefs, "data", previous, json)

    private suspend fun compareAndSet(ref: com.google.firebase.firestore.DocumentReference,
        field: String, previous: String?, json: String): Boolean {
        checkUser()
        return db.runTransaction { t ->
            val old = t.get(ref).getString(field)
            checkUser()
            if (old != previous) return@runTransaction false
            if (json != old) t.set(ref, mapOf(field to json))
            true
        }.awaitSync().also { checkUser() }
    }

    private fun DocumentSnapshot.info() = Header(checkNotNull(getString("kind")), checkNotNull(getLong("bytes")))
    override suspend fun list(): Map<String, Header> {
        checkUser()
        return objects.get(Source.SERVER).awaitSync().also { checkUser() }.documents.associate { it.id to it.info() }
    }
    override suspend fun header(key: String): Header? {
        checkUser()
        return objects.document(key).get(Source.SERVER).awaitSync().also { checkUser() }.takeIf { it.exists() }?.info()
    }
    private fun partRef(key: String, number: Int) = objects.document(key).collection("parts").document(number.toString())
    override suspend fun putPart(key: String, number: Int, content: ByteArray) {
        checkUser()
        partRef(key, number).set(mapOf("data" to Blob.fromBytes(content))).awaitSync()
        checkUser()
    }
    override suspend fun part(key: String, number: Int): ByteArray {
        checkUser()
        return checkNotNull(partRef(key, number).get(Source.SERVER).awaitSync().getBlob("data")).toBytes().also { checkUser() }
    }

    // Publish the manifest last. A second client cannot fork the same generation.
    override suspend fun publish(key: String, header: Header, generation: Generation?) {
        checkUser()
        val ref = objects.document(key)
        db.runTransaction { t ->
            val existing = t.get(ref)
            checkUser()
            if (existing.exists()) {
                check(existing.info() == header)
                return@runTransaction true
            }
            if (generation != null) {
                val head = home.collection("heads").document(generation.id)
                val number = t.get(head).getLong("generation") ?: 0
                check(number + 1 == generation.number)
                t.set(head, mapOf("generation" to generation.number, "label" to key))
            }
            checkUser()
            t.set(ref, mapOf("kind" to header.kind, "bytes" to header.bytes))
            true
        }.awaitSync()
        checkUser()
    }
}
