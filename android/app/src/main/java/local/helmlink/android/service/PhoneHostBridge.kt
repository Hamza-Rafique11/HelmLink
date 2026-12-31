package local.helmlink.android.service

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import local.helmlink.android.core.PhoneHostHandler
import local.helmlink.android.core.SafePaths
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Native Android host RPC handler (clipboard, files, installed launcher apps, screen info, input).
 * All filesystem operations are strictly confined to app-scoped HelmLinkFiles via SafePaths.
 */
class PhoneHostBridge(
    private val context: Context,
    private val deviceName: String,
    private val controlAllowed: Boolean
) : PhoneHostHandler {

    private val filesRoot: File
        get() = File(context.getExternalFilesDir(null) ?: context.filesDir, "HelmLinkFiles").apply { mkdirs() }

    override fun hello(): JSONObject {
        val (w, h) = RemoteInputService.screenSize(context)
        val inputCap = if (controlAllowed && RemoteInputService.instance != null) "touch" else "none"
        return JSONObject()
            .put("platform", "android")
            .put("name", deviceName)
            .put(
                "caps",
                JSONObject()
                    .put("host", true)
                    .put("control", true)
                    .put("input", inputCap)
                    .put("clipboard", true)
                    .put("files", true)
                    .put("apps", true)
            )
            .put("screen", JSONObject().put("id", "0").put("w", w).put("h", h))
    }

    override fun onInput(ev: JSONObject) {
        if (!controlAllowed) return
        RemoteInputService.instance?.handle(ev)
    }

    override suspend fun onRpc(method: String, params: JSONObject): Any? = when (method) {
        "clip.get" -> withContext(Dispatchers.Main) {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val text = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
            JSONObject().put("text", text)
        }
        "clip.set" -> withContext(Dispatchers.Main) {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("HelmLink", params.optString("text")))
            JSONObject()
        }
        "fs.roots" -> JSONArray().put(
            JSONObject().put("name", "HelmLink Files").put("path", filesRoot.absolutePath)
        )
        "fs.list" -> {
            val baseCanonical = filesRoot.canonicalPath
            val dir = resolveSafeFile(params.optString("path", filesRoot.absolutePath))
            if (!dir.exists() || !dir.isDirectory) throw IllegalArgumentException("Folder does not exist")
            val entries = JSONArray()
            val list = dir.listFiles()?.sortedWith(compareByDescending<File> { it.isDirectory }.thenBy { it.name.lowercase() }).orEmpty()
            for (f in list.take(2000)) {
                if (f.name.startsWith(".")) continue
                entries.put(
                    JSONObject()
                        .put("name", f.name)
                        .put("path", f.absolutePath)
                        .put("dir", f.isDirectory)
                        .put("size", if (f.isDirectory) JSONObject.NULL else f.length())
                        .put("mtime", f.lastModified())
                )
            }
            val parent = dir.parentFile?.takeIf { p ->
                val cp = p.canonicalPath
                cp == baseCanonical || cp.startsWith(baseCanonical + File.separator)
            }?.absolutePath
            JSONObject()
                .put("path", dir.absolutePath)
                .put("parent", parent ?: JSONObject.NULL)
                .put("entries", entries)
        }
        "apps.list" -> listInstalledApps()
        "apps.open" -> {
            val pkg = params.optString("id")
            val intent = context.packageManager.getLaunchIntentForPackage(pkg)
                ?: throw IllegalArgumentException("App is not installed")
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            JSONObject()
        }
        "screen.list" -> {
            val (w, h) = RemoteInputService.screenSize(context)
            JSONArray().put(
                JSONObject().put("id", "0").put("name", "Phone screen").put("w", w).put("h", h).put("primary", true)
            )
        }
        else -> throw IllegalArgumentException("Unsupported method on Android: $method")
    }

    override fun openRead(path: String): Pair<JSONObject, File> {
        val f = resolveSafeFile(path)
        if (!f.exists() || f.isDirectory) throw IllegalArgumentException("File not found")
        if (f.length() > SafePaths.MAX_TRANSFER_BYTES) {
            throw IllegalArgumentException("File exceeds ${SafePaths.MAX_TRANSFER_BYTES / (1024 * 1024)} MB limit")
        }
        return JSONObject().put("name", f.name).put("size", f.length()) to f
    }

    override fun saveUpload(dir: String?, name: String, stagedFile: File): String {
        val folder = if (dir.isNullOrBlank()) filesRoot else resolveSafeFile(dir)
        val target = SafePaths.resolveUniqueChild(folder, name)
        if (!stagedFile.renameTo(target)) {
            stagedFile.copyTo(target, overwrite = false)
            stagedFile.delete()
        }
        return target.absolutePath
    }

    private fun resolveSafeFile(path: String): File =
        SafePaths.resolveInside(filesRoot, File(path))

    private fun listInstalledApps(): JSONArray {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val infos = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, 0)
        }
        val seen = mutableSetOf<String>()
        val arr = JSONArray()
        infos
            .filter { it.activityInfo.packageName != context.packageName && seen.add(it.activityInfo.packageName) }
            .sortedBy { it.loadLabel(pm).toString().lowercase() }
            .forEach {
                arr.put(
                    JSONObject()
                        .put("id", it.activityInfo.packageName)
                        .put("name", it.loadLabel(pm).toString())
                )
            }
        return arr
    }
}
