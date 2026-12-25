package cc.duo.torrent

import android.Manifest
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.EditText

internal abstract class Actions : Design() {
    private var pendingStart: String? = null
    private var exportId: String? = null
    private var exportIndex = -1
    private var exportUri: String? = null
    private var asked = false

    abstract fun navigate(section: Int, detail: String? = null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingStart = savedInstanceState?.getString("pending")
        exportId = savedInstanceState?.getString("export")
        exportIndex = savedInstanceState?.getInt("index") ?: -1
        exportUri = savedInstanceState?.getString("uri")
        asked = savedInstanceState?.getBoolean("asked") ?: false
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("pending", pendingStart)
        outState.putString("export", exportId)
        outState.putString("uri", exportUri)
        outState.putInt("index", exportIndex)
        outState.putBoolean("asked", asked)
        super.onSaveInstanceState(outState)
    }

    fun addSource() {
        menu("Добавить загрузку", listOf(
            "Файлы .torrent" to { choose() },
            "Magnet-ссылка" to { magnetDialog("") },
        ))
    }

    fun magnetDialog(initial: String) {
        val link = EditText(this).apply {
            hint = "magnet:?xt=urn:btih:…"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine()
            setText(initial.take(32768))
        }
        val content = column().apply {
            pad(22, 10)
            put(link)
            put(label("Только публичные раздачи v1. Поиск метаданных использует DHT и выбранные сети вне VPN. Скачивание файлов начнётся по вашей команде.", 13), 12)
        }
        val dialog = AlertDialog.Builder(this).setTitle("Magnet-ссылка").setView(content)
            .setNegativeButton("Отмена", null).setPositiveButton("Найти", null).show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val magnet = runCatching { Magnet(link.text.toString().trim()) }.getOrNull()
            if (magnet == null) {
                link.error = "Нужна ссылка с хешем BitTorrent v1"
            } else {
                dialog.dismiss()
                navigate(0)
                Client.resolve(magnet)
            }
        }
    }

    private fun choose() {
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }, PICK)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data == null) return
        when (requestCode) {
            PICK -> {
                val sources = buildList {
                    data.data?.let(::add)
                    data.clipData?.let { clip ->
                        for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let(::add)
                    }
                }
                Client.add(sources.distinct())
                navigate(0)
            }
            COPY -> {
                val destination = data.data ?: return
                val id = exportId ?: return
                val index = exportIndex
                val uri = exportUri
                exportId = null
                val item = Client.items.find { it.id == id }
                val file = Client.files.find {
                    it.task == id && it.index == index && it.uri.toString() == uri
                }
                if (item == null || file == null) {
                    toast("Исходный файл недоступен. Повторите сохранение.")
                    return
                }
                Client.edit(item, "Копия сохранена") { copy(file, destination) }
            }
        }
    }

    fun startItem(item: Item) {
        if (Client.magnet != null) {
            toast("Дождитесь окончания поиска метаданных или отмените его")
            return
        }
        if ((Client.fileBusy && !Client.running) || Client.stopping) return
        if (Client.active == item.id) {
            Client.requestStop()
            startService(Intent(this, TransferService::class.java).setAction(TransferService.PAUSE))
            return
        }
        if (item.complete) {
            navigate(0, item.id)
            return
        }
        if (Client.running) {
            if (item.id in Client.queue) Client.dequeue(item.id)
            else Client.schedule(Client.queue + item.id)
            return
        }
        pendingStart = item.id
        if (Build.VERSION.SDK_INT >= 33 && !asked &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            asked = true
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), NOTIFICATIONS)
        } else startPending()
    }

    private fun startPending() {
        val id = pendingStart ?: return
        pendingStart = null
        if (Client.running || Client.fileBusy || Client.items.none { it.id == id && !it.complete }) return
        runCatching {
            startForegroundService(Intent(this, TransferService::class.java)
                .putExtra(TransferService.ITEM, id))
        }.onFailure { toast("Не удалось запустить фоновую загрузку") }
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (code == NOTIFICATIONS) {
            if (results.firstOrNull() != PackageManager.PERMISSION_GRANTED) {
                toast("Уведомления отключены. Разрешить их можно в разделе «Сеть».")
            }
            startPending()
        }
    }

    fun notificationSettings(channel: String? = null) {
        val intent = if (channel == null) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
        } else {
            Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_CHANNEL_ID, channel)
        }
        intent.putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        runCatching { startActivity(intent) }
            .onFailure { toast("Откройте настройки уведомлений DUO Torrent в Android") }
    }

    fun menu(title: String, choices: List<Pair<String, () -> Unit>>) {
        val heading = label(title, 17, ink, true).apply {
            limit(3)
            setPadding(dp(23), dp(20), dp(23), dp(8))
        }
        AlertDialog.Builder(this).setCustomTitle(heading)
            .setItems(choices.map { it.first }.toTypedArray()) { _, i -> choices[i].second() }
            .setNegativeButton("Отмена", null).show()
    }

    private fun confirm(title: String, message: String, button: String, run: () -> Unit) {
        val dialog = AlertDialog.Builder(this).setTitle(title).setMessage(message)
            .setNegativeButton("Отмена", null).setPositiveButton(button) { _, _ -> run() }.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(danger)
    }

    fun itemMenu(item: Item) {
        val id = item.id
        val commands = mutableListOf<Pair<String, () -> Unit>>()
        commands.add("Состав и сведения" to { navigate(0, id) })
        if (Client.active == id) {
            commands.add("Приостановить очередь" to { startItem(item) })
        } else if (item.complete) {
            if (Client.available(item) == 0) {
                commands.add("Подготовить повторную загрузку" to { Client.reset(item) })
            }
            commands.add("Убрать из списка, оставить файлы" to {
                confirm("Убрать из DUO?", "Файлы останутся в памяти устройства. Запись исчезнет из загрузок и библиотеки.", "Убрать") {
                    Client.edit(item, "Запись убрана", true) { remove(item, false) }
                }
            })
            commands.add("Удалить вместе с файлами" to {
                confirm("Удалить загрузку и её файлы?", "${item.name}\n\nВсе доступные файлы этой задачи будут удалены с устройства без возможности восстановления.", "Удалить") {
                    Client.edit(item, "Загрузка удалена", true) { remove(item, true) }
                }
            })
        } else {
            if (id in Client.queue) {
                commands.add("Убрать из очереди" to { Client.dequeue(id) })
            } else {
                commands.add("В конец очереди" to { Client.schedule(Client.queue + id) })
            }
            if (Client.queue.firstOrNull() != id) {
                commands.add("В начало очереди" to { Client.schedule(listOf(id) + Client.queue) })
            }
            commands.add("Отменить и удалить данные" to {
                confirm("Отменить загрузку?", "${item.name}\n\nНезавершённые файлы и сохранённый прогресс будут удалены.", "Удалить") {
                    Client.edit(item, "Загрузка удалена", true) { remove(item, true) }
                }
            })
        }
        menu(item.name, commands)
    }

    fun showDownloads() {
        runCatching { startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS)) }
            .onFailure { toast("Откройте папку Download/DUO в файловом менеджере") }
    }

    fun open(file: SavedFile) {
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(file.uri, file.mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        runCatching { startActivity(view) }.onFailure { toast("Нет приложения для этого типа файла") }
    }

    private fun share(file: SavedFile) {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = file.mime
            putExtra(Intent.EXTRA_STREAM, file.uri)
            clipData = ClipData.newRawUri(file.name, file.uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { startActivity(Intent.createChooser(send, "Поделиться файлом")) }
            .onFailure { toast("Не удалось открыть список приложений") }
    }

    private fun export(file: SavedFile) {
        exportId = file.task
        exportIndex = file.index
        exportUri = file.uri.toString()
        runCatching {
            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = file.mime
                putExtra(Intent.EXTRA_TITLE, file.name)
            }, COPY)
        }.onFailure { toast("Не удалось выбрать место для копии") }
    }

    private fun renameFile(item: Item, file: SavedFile) {
        val suffix = file.name.lastIndexOf('.').takeIf { it > 0 }?.let { file.name.substring(it) }.orEmpty()
        val field = EditText(this).apply {
            setSingleLine()
            setText(file.name.removeSuffix(suffix))
            selectAll()
        }
        val panel = row().apply {
            pad(22, 10)
            put(field, flex = true)
            if (suffix.isNotEmpty()) put(label(suffix.take(12)), left = 5)
        }
        val dialog = AlertDialog.Builder(this).setTitle("Переименовать файл").setView(panel)
            .setNegativeButton("Отмена", null).setPositiveButton("Сохранить", null).show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val value = field.text.toString().trim()
            val name = value + suffix
            if (value.isBlank() || name == "." || name == ".." || name.toByteArray().size > 240 ||
                name.any { it.isISOControl() || it in "/\\:*?\"<>|" }) {
                field.error = "Введите допустимое имя файла"
            } else {
                dialog.dismiss()
                if (name != file.name) Client.edit(item, "Имя изменено") { rename(file, name) }
            }
        }
    }

    fun fileMenu(file: SavedFile) {
        val item = Client.items.find { it.id == file.task } ?: return
        menu(file.name, listOf(
            "Открыть" to { open(file) },
            "Поделиться" to { share(file) },
            "Сохранить копию…" to { export(file) },
            "Переименовать" to { renameFile(item, file) },
            "О раздаче" to { navigate(0, item.id) },
            "Удалить файл" to {
                confirm("Удалить файл с устройства?", "${file.name}\n${file.folder}\n\nБезвозвратно будет удалён только этот файл размером ${amount(file.size)}.", "Удалить") {
                    Client.edit(item, "Файл удалён") { delete(file) }
                }
            },
        ))
    }

    companion object {
        const val PICK = 1
        const val NOTIFICATIONS = 2
        const val COPY = 3
    }
}
