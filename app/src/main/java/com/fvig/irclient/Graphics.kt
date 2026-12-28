package com.fvig.irclient

import android.app.Activity
import android.content.*
import android.graphics.*
import android.net.Uri
import android.opengl.GLES20.*
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract as Docs
import android.view.View
import android.widget.*
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

const val IMPORT_REQUEST = 2
private fun root(c: Context) = File(c.filesDir, "retroarch")

/** Copies a picked folder, keeping its layout so that presets find their relative files. */
fun importFolder(c: Context, tree: Uri, id: String = Docs.getTreeDocumentId(tree), to: File = root(c)) {
    to.mkdirs()
    val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE)
    c.contentResolver.query(Docs.buildChildDocumentsUriUsingTree(tree, id), columns, null, null, null)!!.use {
        while (it.moveToNext()) {
            val child = it.getString(0)
            val file = File(to, File(it.getString(1)).name)
            if (it.getString(2) == Document.MIME_TYPE_DIR) importFolder(c, tree, child, file)
            else if (file.extension.lowercase() in listOf("glsl", "glslp", "cfg", "png", "jpg"))
                c.contentResolver.openInputStream(Docs.buildDocumentUriUsingTree(tree, child))!!.use { src ->
                    file.outputStream().use { out -> src.copyTo(out) }
                }
        }
    }
}

fun graphicsView(a: Activity, prefs: SharedPreferences, done: () -> Unit): View {
    val box = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setPadding(64, 32, 64, 32) }
    val integer = CheckBox(a).apply {
        text = "Linear scaling (whole multiples: 1x, 2x, 3x...)"; isChecked = prefs.getBoolean("integer", false)
        setOnCheckedChangeListener { _, on -> prefs.edit().putBoolean("integer", on).apply() }
    }
    box.addView(integer)
    fun choice(key: String, label: String, values: List<String>) {
        box.addView(TextView(a).apply { text = label })
        box.addView(Spinner(a).apply {
            adapter = ArrayAdapter(a, android.R.layout.simple_spinner_dropdown_item, listOf("None") + values)
            setSelection(values.indexOf(prefs.getString(key, "")) + 1)
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, v: View?, i: Int, id: Long) {
                    prefs.edit().putString(key, if (i == 0) "" else values[i - 1]).apply()
                }
                override fun onNothingSelected(p: AdapterView<*>?) {}
            }
        })
    }
    val files = root(a).walk().filter { it.isFile }.map { it.relativeTo(root(a)).path }.sorted().toList()
    choice("filter", "Filter", listOf("Scale2x"))
    choice("shader", "Shader (.glsl / .glslp)", files.filter { it.endsWith(".glsl") || it.endsWith(".glslp") })
    choice("overlay", "Overlay (.cfg)", files.filter { it.endsWith(".cfg") })
    fun button(label: String, action: () -> Unit) =
        box.addView(Button(a).apply { text = label; setOnClickListener { action() } })
    button("Import RetroArch folder") { a.startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), IMPORT_REQUEST) }
    button("Back", done)
    return ScrollView(a).apply { addView(box) }
}

/** key = value lines, as used by .glslp presets and overlay .cfg files. */
private fun config(f: File) = f.readLines().map { it.trim() }.filter { !it.startsWith("#") && '=' in it }
    .associate { it.substringBefore('=').trim() to it.substringAfter('=').substringBefore('#').trim().trim('"') }

private const val PLAIN = """
#ifdef VERTEX
attribute vec4 VertexCoord; attribute vec2 TexCoord; varying vec2 uv;
void main() { gl_Position = VertexCoord; uv = TexCoord; }
#else
precision mediump float; varying vec2 uv; uniform sampler2D Texture;
void main() { gl_FragColor = texture2D(Texture, uv); }
#endif
"""

private fun buffer(vararg v: Float) = ByteBuffer.allocateDirect(v.size * 4).order(ByteOrder.nativeOrder())
    .asFloatBuffer().apply { put(v); position(0) }

private fun program(source: String): Int {
    val version = source.lineSequence().firstOrNull { it.startsWith("#version") } ?: ""
    val body = if (version.isEmpty()) source else source.replace(version, "")
    val p = glCreateProgram()
    for ((type, name) in listOf(GL_VERTEX_SHADER to "VERTEX", GL_FRAGMENT_SHADER to "FRAGMENT")) {
        val s = glCreateShader(type)
        glShaderSource(s, "$version\n#define $name\n#define PARAMETER_UNIFORM\n$body")
        glCompileShader(s)
        glAttachShader(p, s)
    }
    glBindAttribLocation(p, 0, "VertexCoord")
    glBindAttribLocation(p, 1, "TexCoord")
    glLinkProgram(p)
    val ok = IntArray(1)
    glGetProgramiv(p, GL_LINK_STATUS, ok, 0)
    check(ok[0] != 0) { "shader did not link: " + glGetProgramInfoLog(p) }
    return p
}

private fun texture(): Int {
    val id = IntArray(1)
    glGenTextures(1, id, 0)
    glBindTexture(GL_TEXTURE_2D, id[0])
    for (side in intArrayOf(GL_TEXTURE_WRAP_S, GL_TEXTURE_WRAP_T))
        glTexParameteri(GL_TEXTURE_2D, side, GL_CLAMP_TO_EDGE)
    filtering(true)
    return id[0]
}

private fun filtering(linear: Boolean) {
    val mode = if (linear) GL_LINEAR else GL_NEAREST
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, mode)
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, mode)
}

private fun scale2x(b: Bitmap): Bitmap {
    val w = b.width; val h = b.height
    val src = IntArray(w * h).also { b.getPixels(it, 0, w, 0, 0, w, h) }
    val out = IntArray(w * h * 4)
    for (y in 0 until h) for (x in 0 until w) {
        val i = y * w + x
        val p = src[i]
        val up = if (y > 0) src[i - w] else p
        val down = if (y < h - 1) src[i + w] else p
        val left = if (x > 0) src[i - 1] else p
        val right = if (x < w - 1) src[i + 1] else p
        val o = y * w * 4 + x * 2
        val edge = up != down && left != right
        out[o] = if (edge && left == up) left else p
        out[o + 1] = if (edge && up == right) right else p
        out[o + w * 2] = if (edge && left == down) left else p
        out[o + w * 2 + 1] = if (edge && down == right) right else p
    }
    return Bitmap.createBitmap(out, w * 2, h * 2, Bitmap.Config.ARGB_8888)
}

class Renderer(private val context: Context, private val view: MirrorView, private val area: RectF,
               private val integer: Boolean) : GLSurfaceView.Renderer {
    private class Pass(val program: Int, val linear: Boolean, val type: Pair<String, String>,
                       val scale: Pair<Float, Float>, val params: Map<String, Float>) {
        var tex = 0; var fbo = 0; var w = 0; var h = 0
    }
    private val prefs = context.getSharedPreferences("cfg", Context.MODE_PRIVATE)
    private var passes = listOf<Pass>()
    private var plain = 0
    private var source = 0
    private var overlay = 0
    private var viewW = 1
    private var viewH = 1
    private var frames = 0
    private var last: Bitmap? = null
    private var w = 1
    private var h = 1
    private val identity = floatArrayOf(1f,0f,0f,0f, 0f,1f,0f,0f, 0f,0f,1f,0f, 0f,0f,0f,1f)
    private val quad = buffer(-1f,-1f, 1f,-1f, -1f,1f, 1f,1f)
    private val upright = buffer(0f,0f, 1f,0f, 0f,1f, 1f,1f)
    private val flipped = buffer(0f,1f, 1f,1f, 0f,0f, 1f,0f)

    private fun load(path: String): List<Pass> {
        val file = File(root(context), path)
        val preset = if (file.extension == "glslp") config(file) else mapOf("shaders" to "1", "shader0" to file.name)
        val loaded = (0 until preset.getValue("shaders").toInt()).map { i ->
            val text = File(file.parentFile, preset.getValue("shader$i")).readText()
            val params = Regex("""#pragma parameter (\w+) "[^"]*" (\S+)""").findAll(text).associate {
                val name = it.groupValues[1]
                name to (preset[name] ?: it.groupValues[2]).toFloat()
            }
            fun get(key: String, axis: String) = preset["${key}_$axis$i"] ?: preset["$key$i"]
            Pass(program(text), preset["filter_linear$i"]?.toBoolean() ?: !integer,
                (get("scale_type", "x") ?: "source") to (get("scale_type", "y") ?: "source"),
                (get("scale", "x")?.toFloat() ?: 1f) to (get("scale", "y")?.toFloat() ?: 1f), params)
        }
        // The shaders draw at a whole multiple of the picture; this last pass fits that to the screen
        return loaded + Pass(plain, true, "source" to "source", 1f to 1f, emptyMap())
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        glPixelStorei(GL_UNPACK_ALIGNMENT, 1)
        plain = program(PLAIN)
        source = texture()
        last = null
        val shader = prefs.getString("shader", "")!!
        passes = runCatching { if (shader.isEmpty()) null else load(shader) }
            .onFailure { e ->
                android.util.Log.w("irclient", "shader", e)
                view.post { Toast.makeText(context, "Shader could not be loaded", Toast.LENGTH_LONG).show() }
            }.getOrNull() ?: listOf(Pass(plain, !integer, "source" to "source", 1f to 1f, emptyMap()))
        overlay = 0
        val cfg = prefs.getString("overlay", "")!!
        if (cfg.isNotEmpty()) runCatching {
            val file = File(root(context), cfg)
            val image = BitmapFactory.decodeFile(File(file.parentFile, config(file).getValue("overlay0_overlay")).path)!!
            overlay = texture()
            GLUtils.texImage2D(GL_TEXTURE_2D, 0, image, 0)
        }.onFailure { android.util.Log.w("irclient", "overlay", it) }
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) { viewW = width; viewH = height }

    private fun draw(program: Int, tex: Int, linear: Boolean, coords: java.nio.FloatBuffer) {
        glUseProgram(program)
        glActiveTexture(GL_TEXTURE0)
        glBindTexture(GL_TEXTURE_2D, tex)
        filtering(linear)
        glUniform1i(glGetUniformLocation(program, "Texture"), 0)
        glVertexAttribPointer(0, 2, GL_FLOAT, false, 0, quad)
        glVertexAttribPointer(1, 2, GL_FLOAT, false, 0, coords)
        glEnableVertexAttribArray(0)
        glEnableVertexAttribArray(1)
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)
    }

    override fun onDrawFrame(gl: GL10?) {
        val frame = view.frame
        if (frame !== last || frame == null) {
            val image = frame?.let { if (prefs.getString("filter", "") == "Scale2x") scale2x(it) else it }
                ?: Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
            glBindTexture(GL_TEXTURE_2D, source)
            GLUtils.texImage2D(GL_TEXTURE_2D, 0, image, 0)
            w = image.width; h = image.height
            last = frame
        }
        frames++
        var input = source
        var iw = w; var ih = h
        for ((index, p) in passes.withIndex()) {
            val end = index == passes.lastIndex
            fun size(type: String, scale: Float, from: Int, out: Float) = when (type) {
                "viewport" -> out * scale
                "absolute" -> scale
                else -> from * scale
            }.toInt().coerceIn(1, 4096)
            // Grid and scanline shaders are only even at a whole multiple, so e.g. 4.5x is drawn at 9x
            val exact = area.width() / w
            val whole = if (exact % 1f < 0.001f) exact.toInt() else kotlin.math.ceil(exact * 2).toInt()
            val last = index == passes.lastIndex - 1
            val k = whole.coerceIn(1, 4096 / maxOf(w, h))
            val ow = if (last) w * k else if (end) area.width().toInt() else size(p.type.first, p.scale.first, iw, area.width())
            val oh = if (last) h * k else if (end) area.height().toInt() else size(p.type.second, p.scale.second, ih, area.height())
            if (!end && (p.w != ow || p.h != oh)) {
                if (p.fbo == 0) {
                    p.tex = texture()
                    val id = IntArray(1); glGenFramebuffers(1, id, 0); p.fbo = id[0]
                }
                glBindTexture(GL_TEXTURE_2D, p.tex)
                glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, ow, oh, 0, GL_RGBA, GL_UNSIGNED_BYTE, null)
                glBindFramebuffer(GL_FRAMEBUFFER, p.fbo)
                glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, p.tex, 0)
                p.w = ow; p.h = oh
            }
            glBindFramebuffer(GL_FRAMEBUFFER, if (end) 0 else p.fbo)
            if (end) {
                glViewport(0, 0, viewW, viewH)
                glClearColor(0f, 0f, 0f, 1f)
                glClear(GL_COLOR_BUFFER_BIT)
                glViewport(area.left.toInt(), viewH - area.bottom.toInt(), ow, oh)
            } else glViewport(0, 0, ow, oh)
            glUseProgram(p.program)
            fun at(name: String) = glGetUniformLocation(p.program, name)
            glUniformMatrix4fv(at("MVPMatrix"), 1, false, identity, 0)
            glUniform2f(at("TextureSize"), iw.toFloat(), ih.toFloat())
            glUniform2f(at("InputSize"), iw.toFloat(), ih.toFloat())
            glUniform2f(at("OutputSize"), ow.toFloat(), oh.toFloat())
            glUniform1i(at("FrameCount"), frames)
            glUniform1i(at("FrameDirection"), 1)
            p.params.forEach { (name, value) -> glUniform1f(at(name), value) }
            glActiveTexture(GL_TEXTURE1)
            glBindTexture(GL_TEXTURE_2D, source)
            glUniform1i(at("OrigTexture"), 1)
            glUniform2f(at("OrigTextureSize"), w.toFloat(), h.toFloat())
            glUniform2f(at("OrigInputSize"), w.toFloat(), h.toFloat())
            glVertexAttrib4f(2, 1f, 1f, 1f, 1f)
            draw(p.program, input, p.linear, if (end) flipped else upright)
            input = p.tex; iw = ow; ih = oh
        }
        if (overlay != 0) {
            glViewport(0, 0, viewW, viewH)
            glEnable(GL_BLEND)
            glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA)   // Android bitmaps are premultiplied
            draw(plain, overlay, true, flipped)
            glDisable(GL_BLEND)
        }
    }
}
