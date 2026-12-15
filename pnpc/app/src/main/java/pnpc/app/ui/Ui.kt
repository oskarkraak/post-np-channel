package pnpc.app.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.webkit.MimeTypeMap
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File

/** Small helpers for building screens in code. */
object Ui {
    val main = Handler(Looper.getMainLooper())

    fun dp(ctx: Context, v: Int): Int = (v * ctx.resources.displayMetrics.density).toInt()

    fun column(ctx: Context, pad: Int = 16): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        val p = dp(ctx, pad)
        setPadding(p, p, p, p)
    }

    fun row(ctx: Context, vararg views: View): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        views.forEach { addView(it) }
    }

    fun text(ctx: Context, s: CharSequence, size: Float = 16f, bold: Boolean = false, dim: Boolean = false): TextView = TextView(ctx).apply {
        text = s
        textSize = size
        if (bold) setTypeface(typeface, Typeface.BOLD)
        if (dim) alpha = 0.7f
        setPadding(0, dp(ctx, 4), 0, dp(ctx, 4))
    }

    fun title(ctx: Context, s: String) = text(ctx, s, 20f, bold = true).apply { setPadding(0, dp(ctx, 12), 0, dp(ctx, 6)) }

    fun button(ctx: Context, label: String, onClick: () -> Unit): Button = Button(ctx).apply {
        text = label
        isAllCaps = false
        setOnClickListener { onClick() }
    }

    fun edit(ctx: Context, hint: String, value: String? = null, singleLine: Boolean = true): EditText = EditText(ctx).apply {
        this.hint = hint
        setText(value ?: "")
        if (singleLine) {
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
    }

    fun scroll(ctx: Context, child: View): ScrollView = ScrollView(ctx).apply { addView(child) }

    fun full(v: View): View = v.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT) }

    fun weight(v: View, w: Float = 1f): View = v.apply { layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, w) }

    fun bubble(color: Int, ctx: Context) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(ctx, 14).toFloat()
    }

    fun toast(ctx: Context, s: String) = main.post { Toast.makeText(ctx, s, Toast.LENGTH_LONG).show() }

    fun confirm(a: Activity, title: String, message: String, yes: String, action: () -> Unit) {
        AlertDialog.Builder(a).setTitle(title).setMessage(message).setPositiveButton(yes) { _, _ -> action() }.setNegativeButton("Cancel", null).show()
    }

    fun ask(a: Activity, title: String, hint: String, value: String?, ok: String, action: (String) -> Unit) {
        val e = edit(a, hint, value)
        val box = column(a, 20).apply { addView(e) }
        AlertDialog.Builder(a).setTitle(title).setView(box).setPositiveButton(ok) { _, _ -> action(e.text.toString().trim()) }.setNegativeButton("Cancel", null).show()
    }

    val accent = Color.rgb(0x2e, 0x7d, 0x5b)

    /**
     * Keeps a screen's content clear of the status bar, action bar, navigation bar, display cutout
     * and keyboard. From Android 15 an app targeting it is drawn edge to edge: the platform action
     * bar then lies over the content instead of pushing it down, and the insets the content receives
     * include the action bar's height. On older versions the framework has already made room, and
     * the insets that reach the content are zero.
     */
    fun fitSystemBars(a: Activity) {
        val content = a.findViewById<ViewGroup>(android.R.id.content) ?: return
        content.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val i = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
                v.setPadding(i.left, i.top, i.right, i.bottom)
                WindowInsets.CONSUMED
            } else {
                @Suppress("DEPRECATION")
                v.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
                @Suppress("DEPRECATION")
                insets.consumeSystemWindowInsets()
            }
        }
        content.requestApplyInsets()
    }
}

/**
 * Serves the app's own files (received media, exported packets) to other apps for viewing and
 * sharing, one grant at a time. content://pnpc.app.files/<path under the app's files or cache>.
 */
class FilesProvider : ContentProvider() {
    override fun onCreate() = true

    private fun file(uri: Uri): File {
        val ctx = context!!
        val rel = uri.path?.trimStart('/') ?: throw SecurityException()
        val base = when {
            rel.startsWith("media/") -> ctx.filesDir
            rel.startsWith("export/") -> ctx.cacheDir
            else -> throw SecurityException("not shared")
        }
        val f = File(base, rel).canonicalFile
        if (!f.path.startsWith(File(base, rel.substringBefore('/')).canonicalPath + File.separator)) throw SecurityException()
        return f
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
        ParcelFileDescriptor.open(file(uri), ParcelFileDescriptor.MODE_READ_ONLY)

    override fun getType(uri: Uri): String = mimeOf(file(uri).name)

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val f = file(uri)
        val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val c = MatrixCursor(cols)
        c.addRow(cols.map { if (it == OpenableColumns.SIZE) f.length() else if (it == OpenableColumns.DISPLAY_NAME) displayName(f) else null }.toTypedArray<Any?>())
        return c
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0

    companion object {
        const val AUTHORITY = "pnpc.app.files"

        fun uriFor(ctx: Context, f: File): Uri {
            val path = when {
                f.path.startsWith(ctx.filesDir.path) -> f.path.removePrefix(ctx.filesDir.path)
                f.path.startsWith(ctx.cacheDir.path) -> f.path.removePrefix(ctx.cacheDir.path)
                else -> throw IllegalArgumentException("not shareable")
            }
            return Uri.parse("content://$AUTHORITY" + path.replace(File.separatorChar, '/'))
        }

        /** Received files are stored as <message id>-<name>; show the name only. */
        fun displayName(f: File): String = if (f.name.length > 17 && f.name[16] == '-') f.name.substring(17) else f.name

        fun mimeOf(name: String): String =
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"

        fun view(a: Activity, f: File, mime: String?) {
            val i = Intent(Intent.ACTION_VIEW).setDataAndType(uriFor(a, f), mime ?: mimeOf(f.name)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            try {
                a.startActivity(i)
            } catch (_: Exception) {
                Ui.toast(a, "No app can open this file.")
            }
        }

        fun share(a: Activity, f: File, mime: String) {
            val i = Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uriFor(a, f)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            a.startActivity(Intent.createChooser(i, "Send packets with"))
        }
    }
}
