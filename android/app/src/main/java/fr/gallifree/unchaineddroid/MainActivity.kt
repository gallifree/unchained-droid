// Unchained Droid: an on-device MCP server that lets an AI assistant control an Android phone.
// Copyright (C) 2026 Gallifree
// This program is free software: you can redistribute it and/or modify it under the terms of the
// GNU General Public License version 3. It comes WITHOUT ANY WARRANTY. See the LICENSE file.
// SPDX-License-Identifier: GPL-3.0-only

package fr.gallifree.unchaineddroid

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import fr.gallifree.unchaineddroid.bridge.NativeBridge
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * The settings screen: server switch, port, token, public URL, permissions, per-tool switches and
 * the audit log. It holds no state: every action is a command to Rust, which answers the full
 * state, and [render] shows it. Plain views built in code keep the Kotlin layer free of layouts.
 */
class MainActivity : AppCompatActivity() {
    private lateinit var server: SwitchCompat
    private lateinit var serverStatus: TextView
    private lateinit var port: EditText
    private lateinit var token: TextView
    private lateinit var tunnel: SwitchCompat
    private lateinit var screen: SwitchCompat
    private lateinit var tunnelStatus: TextView
    private lateinit var permissions: LinearLayout
    private lateinit var audit: TextView
    private val toolSwitches = HashMap<String, SwitchCompat>()
    private val askButtons = HashMap<String, Button>()
    private var state = JSONObject()

    /** True while [render] sets switches, so their listeners ignore it. */
    private var rendering = false
    private val handler = Handler(Looper.getMainLooper())
    private val refresh = object : Runnable {
        override fun run() {
            render(NativeBridge.command("state"))
            handler.postDelayed(this, 2000) // tunnel status and new audit entries
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        state = NativeBridge.command("state")
        // Android may have refused the start attempted in Application.onCreate (process woken in the background).
        if (state.optBoolean("enabled")) UnchainedDroidApp.setServer(this, true)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPaddingRelative(dp(16), dp(8), dp(16), dp(32))
        }
        setContentView(ScrollView(this).apply {
            fitsSystemWindows = true
            addView(root)
        })

        root.heading(getString(R.string.heading_server))
        server = root.switch(getString(R.string.mcp_server)) { on ->
            NativeBridge.command("set", JSONObject().put("enabled", on))
            UnchainedDroidApp.setServer(this, on)
            // The service starts listening a moment later.
            handler.postDelayed({ render(NativeBridge.command("state")) }, 300)
        }
        serverStatus = root.note("")
        val portRow = root.row()
        portRow.addView(TextView(this).apply { text = getString(R.string.port) })
        port = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(state.optInt("port").toString())
            minEms = 4
        }
        portRow.addView(port)
        portRow.button(getString(R.string.apply)) {
            val value = port.text.toString().toIntOrNull()
            if (value == null || value !in 1024..65535) toast(getString(R.string.port_invalid)) else send("set", JSONObject().put("port", value))
        }
        root.note(getString(R.string.token_note))
        token = root.note("").apply {
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        val tokenRow = root.row()
        tokenRow.button(getString(R.string.copy_token)) { copy(state.optString("token")) }
        tokenRow.button(getString(R.string.new_token)) {
            confirm(getString(R.string.new_token_confirm)) { send("new_token") }
        }

        root.heading(getString(R.string.heading_remote))
        tunnel = root.switch(getString(R.string.tunnel_switch)) { on -> send("set", JSONObject().put("tunnel", on)) }
        tunnelStatus = root.note("")
        val tunnelRow = root.row()
        tunnelRow.button(getString(R.string.copy_url)) {
            val url = state.optString("tunnel_url")
            if (url.isEmpty()) toast(getString(R.string.tunnel_not_running)) else copy("$url/${state.optString("token")}")
        }
        tunnelRow.button(getString(R.string.new_url)) { confirm(getString(R.string.new_url_confirm)) { send("rotate_tunnel") } }

        root.heading(getString(R.string.heading_screen))
        screen = root.switch(getString(R.string.screen_switch)) { on -> send("set", JSONObject().put("screen_control", on)) }
        root.note(getString(R.string.screen_note))
        root.note(getString(R.string.sensitive_note))
        val sensitive = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            val apps = state.getJSONArray("sensitive_apps")
            setText((0 until apps.length()).joinToString("\n") { apps.getString(it) })
        }
        root.addView(sensitive)
        root.row().button(getString(R.string.save_list)) {
            send("set", JSONObject().put("sensitive_apps", org.json.JSONArray(sensitive.text.lines())))
            toast(getString(R.string.saved))
        }

        root.heading(getString(R.string.heading_permissions))
        permissions = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(permissions)

        var group = ""
        val tools = state.getJSONArray("tools")
        for (i in 0 until tools.length()) {
            val tool = tools.getJSONObject(i)
            if (tool.getString("group") != group) {
                group = tool.getString("group")
                root.heading(named("group_" + group.lowercase().replace(Regex("[^a-z0-9]"), "_"), group))
            }
            val name = tool.getString("name")
            val row = root.row()
            toolSwitches[name] = SwitchCompat(this).apply {
                text = "${named("tool_$name", tool.getString("title"))}\n$name"
                minHeight = dp(48)
                setOnCheckedChangeListener { _, on -> if (!rendering) send("set_tool", JSONObject().put("name", name).put("enabled", on)) }
            }.also { row.addView(it, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)) }
            // When this tool asks for your approval on the phone. "auto" (screen tools): when the action looks sensitive.
            val levels = if (tool.getBoolean("screen_content")) listOf("never", "auto", "always") else listOf("never", "always")
            askButtons[name] = Button(this).apply {
                setOnClickListener {
                    val next = levels[(levels.indexOf(tag) + 1) % levels.size]
                    send("set_level", JSONObject().put("name", name).put("level", next))
                }
            }.also(row::addView)
        }

        root.heading(getString(R.string.heading_audit))
        audit = root.note("").apply { setTextIsSelectable(true) }
    }

    override fun onResume() {
        super.onResume()
        refresh.run()
    }

    override fun onPause() {
        handler.removeCallbacks(refresh)
        super.onPause()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (grantResults.any { it != android.content.pm.PackageManager.PERMISSION_GRANTED }) Permissions.onDenied(this, requestCode)
    }

    private fun send(cmd: String, args: JSONObject = JSONObject()) = render(NativeBridge.command(cmd, args))

    private fun render(new: JSONObject) {
        state = new
        rendering = true
        server.isChecked = state.optBoolean("enabled")
        val error = state.optString("server_error")
        serverStatus.text = when {
            error.isNotEmpty() -> getString(R.string.server_error, state.optInt("port").toString(), error)
            state.optBoolean("running") -> getString(R.string.status_running, "http://127.0.0.1:${state.optInt("port")}/mcp")
            else -> getString(R.string.status_stopped)
        }
        token.text = state.optString("token")
        tunnel.isChecked = state.optBoolean("tunnel")
        screen.isChecked = state.optBoolean("screen_control")
        val url = state.optString("tunnel_url")
        // Rust reports a status code and a detail (an error, or the port the Exposr server forwards to).
        val code = state.optString("tunnel_status")
        val status = if (code.isEmpty()) "" else named("tunnel_$code", code).format(state.optString("tunnel_detail"), state.optInt("port").toString())
        tunnelStatus.text = when {
            !state.optBoolean("tunnel") -> getString(R.string.tunnel_off)
            !state.optBoolean("running") -> getString(R.string.tunnel_starts)
            url.isEmpty() -> status
            else -> "$status\n$url/<token>"
        }
        val tools = state.getJSONArray("tools")
        for (i in 0 until tools.length()) {
            val tool = tools.getJSONObject(i)
            toolSwitches[tool.getString("name")]?.isChecked = tool.getBoolean("enabled")
            // The level itself is kept in the tag: the label is translated.
            askButtons[tool.getString("name")]?.apply {
                tag = tool.getString("ask")
                text = named("ask_$tag", tag.toString())
            }
        }
        rendering = false

        permissions.removeAllViews()
        val granted = Permissions.status(this)
        for (item in Permissions.items) {
            val row = permissions.row()
            row.addView(
                TextView(this).apply { text = "${if (granted[item.key] == true) "✓" else "✗"} ${getString(item.label)}\n${getString(item.why)}" },
                LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f),
            )
            if (granted[item.key] != true) row.button(getString(R.string.grant)) { Permissions.grant(this, item) }
        }

        val entries = state.getJSONArray("audit")
        audit.text = if (entries.length() == 0) getString(R.string.audit_empty) else (0 until minOf(entries.length(), 100)).joinToString("\n\n") { i ->
            val e = entries.getJSONObject(i)
            val time = TIME.format(Instant.ofEpochMilli(e.getLong("time")).atZone(ZoneId.systemDefault()))
            val failure = if (e.isNull("error")) "" else "\n${e.getString("error")}"
            val where = listOf(e.optString("app"), e.optString("target")).filter { it.isNotEmpty() }.joinToString(" · ")
            listOf("$time  ${e.getString("tool")}  →  ${e.getString("outcome")}", where, e.getString("arguments") + failure).filter { it.isNotEmpty() }.joinToString("\n")
        }
    }

    // ---- Small view helpers ----

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    private fun confirm(question: String, action: () -> Unit) {
        AlertDialog.Builder(this).setMessage(question).setPositiveButton(R.string.replace) { _, _ -> action() }.setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun copy(text: String) {
        val clip = ClipData.newPlainText("Unchained Droid", text)
        // Keeps the secret out of the clipboard preview and keyboard suggestions.
        clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
        getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
    }

    private fun LinearLayout.heading(text: String) = addView(TextView(context).apply {
        this.text = text
        textSize = 18f
        setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(24), 0, dp(8))
    })

    private fun LinearLayout.note(text: String) = TextView(context).apply {
        this.text = text
        setPadding(0, dp(4), 0, dp(4))
    }.also(::addView)

    private fun LinearLayout.row() = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }.also { addView(it, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)) }

    private fun LinearLayout.button(text: String, action: (View) -> Unit) = addView(Button(context).apply {
        this.text = text
        setOnClickListener(action)
    })

    private fun LinearLayout.switch(text: String, changed: (Boolean) -> Unit) = SwitchCompat(context).apply {
        this.text = text
        minHeight = dp(48)
        setOnCheckedChangeListener { _, on -> if (!rendering) changed(on) }
    }.also { addView(it, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)) }

    private companion object {
        val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("dd/MM HH:mm:ss")
    }
}
