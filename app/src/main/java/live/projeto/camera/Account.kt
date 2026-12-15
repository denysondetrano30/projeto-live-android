package live.projeto.camera

import android.content.Context
import android.content.Intent
import android.net.Uri
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.UUID

/**
 * Quem está usando o somun cam (igual ao Account.swift do iPhone): só entra quem está na equipe.
 *
 * "Entrar com Google" abre a página `entrar-cam.html` do site do Diretor no navegador. A página entra
 * com o Google, confere se a conta está ligada a alguém da equipe e volta para o app por
 * `somuncam://entrou?...` com o nome da pessoa e o refresh token da conta (nunca a senha). O token fica
 * só no armazenamento privado do app. Ao abrir, com internet, confere de novo se a pessoa continua na
 * equipe; sem internet não bloqueia (a câmera nunca para por causa disso).
 */
class Account(private val context: Context) {
    data class Volunteer(val name: String, val email: String, val photo: String, val team: String)

    @Volatile var onChange: (() -> Unit)? = null

    var volunteer: Volunteer? = load()
        private set
    var message: String? = null

    val firstName: String
        get() = volunteer?.name?.trim()?.split(" ")?.firstOrNull() ?: ""

    private val prefs get() = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    init {
        current = volunteer?.name
    }

    /** Abre a página de login no navegador. */
    fun signIn(): Intent {
        val state = UUID.randomUUID().toString().replace("-", "")
        prefs.edit().putString(KEY_STATE, state).apply()
        message = null
        return Intent(Intent.ACTION_VIEW, Uri.parse("$SITE?s=$state")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    /** A página voltou por `somuncam://entrou?...`. Devolve true se entrou. */
    fun finish(uri: Uri): Boolean {
        if (uri.scheme != "somuncam" || uri.host != "entrou") return false
        val expected = prefs.getString(KEY_STATE, null)
        val token = uri.getQueryParameter("t")
        val team = uri.getQueryParameter("e")
        if (expected == null || uri.getQueryParameter("s") != expected || token.isNullOrEmpty() || team.isNullOrEmpty()) {
            message = "Não deu para entrar. Tente de novo."
            onChange?.invoke()
            return false
        }
        prefs.edit().remove(KEY_STATE).putString(KEY_TOKEN, token).apply()
        save(
            Volunteer(
                uri.getQueryParameter("n") ?: "",
                uri.getQueryParameter("m") ?: "",
                uri.getQueryParameter("f") ?: "",
                team
            )
        )
        return true
    }

    fun signOut(reason: String? = null) {
        prefs.edit().remove(KEY_TOKEN).remove(KEY_PERSON).apply()
        volunteer = null
        current = null
        message = reason
        onChange?.invoke()
    }

    private fun save(person: Volunteer) {
        val json = JSONObject()
            .put("name", person.name)
            .put("email", person.email)
            .put("photo", person.photo)
            .put("team", person.team)
        prefs.edit().putString(KEY_PERSON, json.toString()).apply()
        volunteer = person
        current = person.name
        message = null
        onChange?.invoke()
    }

    private fun load(): Volunteer? {
        val text = prefs.getString(KEY_PERSON, null) ?: return null
        if (prefs.getString(KEY_TOKEN, null).isNullOrEmpty()) return null
        return try {
            val json = JSONObject(text)
            Volunteer(json.optString("name"), json.optString("email"), json.optString("photo"), json.getString("team"))
        } catch (_: Exception) {
            null
        }
    }

    /** Confere (numa thread) se a pessoa continua na equipe. Chama [onChange] se algo mudou. */
    fun verify() {
        val person = volunteer ?: return
        val token = prefs.getString(KEY_TOKEN, null) ?: return
        Thread({
            val tokens = refresh(token) ?: return@Thread
            if (tokens.invalid) {
                post { signOut("Entre de novo.") }
                return@Thread
            }
            tokens.refresh?.let { prefs.edit().putString(KEY_TOKEN, it).apply() }
            val idToken = tokens.id ?: return@Thread
            when (val result = teamMember(person.team, idToken)) {
                null -> {}
                NOT_IN_TEAM -> post { signOut("Esta conta não está na equipe. Peça um convite.") }
                else -> if (result.isNotEmpty() && result != person.name) post { save(person.copy(name = result)) }
            }
        }, "somun-conta").start()
    }

    private fun post(block: () -> Unit) {
        android.os.Handler(android.os.Looper.getMainLooper()).post(block)
    }

    private class Tokens(val id: String? = null, val refresh: String? = null, val invalid: Boolean = false)

    private fun refresh(token: String): Tokens? = try {
        val connection = URL("https://securetoken.googleapis.com/v1/token?key=$API_KEY").openConnection() as HttpURLConnection
        connection.requestMethod = "POST"
        connection.connectTimeout = 8000
        connection.readTimeout = 8000
        connection.doOutput = true
        connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        val body = "grant_type=refresh_token&refresh_token=" + URLEncoder.encode(token, "UTF-8")
        connection.outputStream.use { it.write(body.toByteArray()) }
        val code = connection.responseCode
        if (code == 400) {
            Tokens(invalid = true)
        } else if (code != 200) {
            null
        } else {
            val json = JSONObject(connection.inputStream.bufferedReader().readText())
            Tokens(json.optString("id_token").ifEmpty { null }, json.optString("refresh_token").ifEmpty { null })
        }
    } catch (_: Exception) {
        null
    }

    /** null = não deu para saber; [NOT_IN_TEAM] = não está; senão o nome (pode ser vazio). */
    private fun teamMember(team: String, idToken: String): String? = try {
        val path = URLEncoder.encode(team, "UTF-8").replace("+", "%20")
        val url = URL("https://firestore.googleapis.com/v1/projects/$PROJECT/databases/(default)/documents/equipe/$path")
        val connection = url.openConnection() as HttpURLConnection
        connection.connectTimeout = 8000
        connection.readTimeout = 8000
        connection.setRequestProperty("Authorization", "Bearer $idToken")
        when (connection.responseCode) {
            403, 404 -> NOT_IN_TEAM
            200 -> {
                val json = JSONObject(connection.inputStream.bufferedReader().readText())
                json.optJSONObject("fields")?.optJSONObject("nome")?.optString("stringValue") ?: ""
            }
            else -> null
        }
    } catch (_: Exception) {
        null
    }

    companion object {
        private const val SITE = "https://denysondetrano30.github.io/projeto-live-diretor/entrar-cam.html"
        private const val API_KEY = "AIzaSyBubqovhUfM_HFrlGfFhBygVg2FjMi5DD0"
        private const val PROJECT = "projeto-live-e7ccb"
        private const val PREFS = "somun.conta"
        private const val KEY_TOKEN = "refreshToken"
        private const val KEY_PERSON = "voluntario"
        private const val KEY_STATE = "estado"
        private const val NOT_IN_TEAM = "\u0000"

        @Volatile private var current: String? = null

        /** Nome que vai para o somun live (`WHO <nome>`), lido de qualquer thread. */
        fun linkName(): String? {
            val name = current?.replace("\n", " ")?.trim() ?: return null
            return if (name.isEmpty()) null else name.take(60)
        }
    }
}
