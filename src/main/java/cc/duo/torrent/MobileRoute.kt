package cc.duo.torrent

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.text.InputType
import android.util.Base64
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import java.security.MessageDigest
import kotlin.concurrent.thread

internal fun Actions.mobileRoute(header: LinearLayout, config: Options): TextView {
    val card = header.card()
    card.put(label("Мобильная загрузка", 18, ink, true))
    val routes = card.put(if (stacked) column() else row(), 14)
    val enabled = config.relayEnabled
    fun editable(): Boolean {
        if (Client.ready && !Client.running && Client.magnet == null) return true
        toast("Дождитесь окончания операции или приостановите загрузку")
        return false
    }
    routes.put(action("Напрямую", filled = !enabled) {
        if (enabled && editable()) Client.configure(config.copy(relayEnabled = false))
    }.apply { isSelected = !enabled }, flex = !stacked)
    routes.put(action("Свой сервер", filled = enabled) {
        if (editable()) editOrigin(config)
    }.apply { isSelected = enabled }, flex = !stacked, left = if (stacked) 0 else 8,
        top = if (stacked) 8 else 0)

    if (enabled) {
        card.put(label(config.relayOrigin, 14, green, true), 14)
        card.put(label("Один поток HTTPS через SIM. Сервер ищет пиров и получает только нужные диапазоны. " +
            "Wi-Fi работает напрямую. Для поиска magnet и приватных раздач нужен Wi-Fi.", 13), 7)
        card.put(action("Изменить адрес", R.drawable.tune, false) {
            if (editable()) editOrigin(config)
        }, 12)
        card.put(action("Открытый ключ телефона", R.drawable.cell, false) {
            showPublicKey()
        }, 8)
    } else {
        card.put(label("Без сервера. Телефон сам соединяется с пирами через выбранные сети. " +
            "Пирам видны адреса этих сетей. Оператор может ограничивать BitTorrent.", 13), 12)
    }
    if (config.mask and 2 == 0) {
        card.put(label("Сейчас работает только Wi-Fi. Для загрузки через SIM включите мобильную сеть выше.",
            13, accent), 10)
    }
    return card.put(label(sp = 13, tint = accent, bold = true), 6)
}

private fun Actions.editOrigin(config: Options) {
    val address = EditText(this).apply {
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        hint = "https://relay.example.org"
        setSingleLine()
        setText(config.relayOrigin)
        setSelection(text.length)
        contentDescription = "HTTPS-адрес сервера"
    }
    val content = column().apply {
        pad(22, 10)
        put(address)
        put(label("Укажите домен с HTTPS без пути и пароля. Зарегистрируйте открытый ключ телефона на сервере. " +
            "Сервер увидит хеш раздачи и ваш мобильный IP.", 13), 12)
    }
    val dialog = AlertDialog.Builder(this).setTitle("Свой сервер").setView(content)
        .setNegativeButton("Отмена", null).setPositiveButton("Сохранить", null).apply {
            if (config.relayOrigin.isNotBlank()) setNeutralButton("Забыть") { _, _ ->
                // Removing a server must not cause a direct mobile transfer.
                Client.configure(config.copy(mask = 1, relayEnabled = false, relayOrigin = ""))
                toast("Адрес удалён. Включён только Wi-Fi.")
            }
        }.show()
    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        val origin = relayOrigin(address.text.toString())
        if (origin == null) {
            address.error = "Нужен адрес вида https://relay.example.org"
        } else {
            Client.configure(config.copy(relayEnabled = true, relayOrigin = origin))
            dialog.dismiss()
        }
    }
}

private fun Actions.showPublicKey() {
    thread(name = "duo-public-key") {
        val result = runCatching {
            val public = PhoneKey.publicKey(PhoneKey.open())
            val digest = MessageDigest.getInstance("SHA-256").digest(public).hex()
            Base64.encodeToString(public, Base64.NO_WRAP) to digest
        }
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            val (encoded, digest) = result.getOrElse {
                toast("Не удалось получить ключ Android Keystore")
                return@runOnUiThread
            }
            AlertDialog.Builder(this).setTitle("Открытый ключ телефона")
                .setMessage("Скопируйте ключ в формате Base64 для регистрации на своём сервере. " +
                    "Сверьте отпечаток SHA-256 после установки.\n\n$digest")
                .setNegativeButton("Закрыть", null)
                .setPositiveButton("Копировать ключ") { _, _ ->
                    getSystemService(ClipboardManager::class.java)
                        .setPrimaryClip(ClipData.newPlainText("DUO public key", encoded))
                    toast("Открытый ключ скопирован")
                }.show()
        }
    }
}
