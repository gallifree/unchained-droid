// Unchained Droid: an on-device MCP server that lets an AI assistant control an Android phone.
// Copyright (C) 2026 Gallifree
// This program is free software: you can redistribute it and/or modify it under the terms of the
// GNU General Public License version 3. It comes WITHOUT ANY WARRANTY. See the LICENSE file.
// SPDX-License-Identifier: GPL-3.0-only

package fr.gallifree.unchaineddroid.caps

import android.content.Context
import android.content.Intent
import fr.gallifree.unchaineddroid.bridge.open
import org.json.JSONArray
import org.json.JSONObject

/** Installed launchable apps (PackageManager). */
class Apps(private val app: Context) {
    fun call(tool: String, a: JSONObject): Any = when (tool) {
        "apps_list" -> {
            val pm = app.packageManager
            val query = a.optString("query")
            val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val apps = pm.queryIntentActivities(launcher, 0)
                .map { it.activityInfo.packageName to it.loadLabel(pm).toString() }
                .distinctBy { it.first }
                .filter { (pkg, label) -> pkg.contains(query, ignoreCase = true) || label.contains(query, ignoreCase = true) }
                .sortedBy { it.second.lowercase() }
                .map { (pkg, label) -> JSONObject().put("package", pkg).put("label", label) }
            JSONObject().put("apps", JSONArray(apps))
        }
        "apps_launch" -> {
            val pkg = a.getString("package")
            app.open(app.packageManager.getLaunchIntentForPackage(pkg) ?: error("No launchable app with package $pkg. Use apps_list."))
            JSONObject().put("launched", pkg)
        }
        else -> error("unknown tool $tool")
    }
}
