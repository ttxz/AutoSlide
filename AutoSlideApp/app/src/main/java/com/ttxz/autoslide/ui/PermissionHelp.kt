package com.ttxz.autoslide.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import com.ttxz.autoslide.R
import com.ttxz.autoslide.core.dpInt
import com.ttxz.autoslide.service.A11yController

private fun dp(context: Context, value: Float): Int = context.dpInt(value)

/**
 * 无障碍 / 受限设置的分品牌开启指南。
 * 由首页权限卡片中无障碍一行的「?」按钮唤起，按机型自动预选对应品牌。
 */
object PermissionHelp {

    private data class Brand(
        val labelRes: Int,
        val stepsRes: Int,
        val match: (String) -> Boolean,
    )

    private val BRANDS = listOf(
        Brand(
            R.string.perm_help_brand_samsung,
            R.string.perm_help_steps_samsung,
        ) { "samsung" in it || "galaxy" in it || it.contains(Regex("sm-[a-z0-9]")) },
        Brand(
            R.string.perm_help_brand_xiaomi,
            R.string.perm_help_steps_xiaomi,
        ) { "xiaomi" in it || "redmi" in it || "poco" in it || "miui" in it || "hyperos" in it },
        Brand(
            R.string.perm_help_brand_huawei,
            R.string.perm_help_steps_huawei,
        ) { "huawei" in it || "honor" in it || "harmony" in it },
        Brand(
            R.string.perm_help_brand_oppo,
            R.string.perm_help_steps_oppo,
        ) { "oppo" in it || "oneplus" in it || "realme" in it || "coloros" in it },
        Brand(
            R.string.perm_help_brand_vivo,
            R.string.perm_help_steps_vivo,
        ) { "vivo" in it || "iqoo" in it || "originos" in it },
        Brand(
            R.string.perm_help_brand_other,
            R.string.perm_help_steps_other,
        ) { true },
    )

    fun show(context: Context) {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context,20f), dp(context,6f), dp(context,20f), dp(context,8f))
        }

        root.addView(
            TextView(context).apply {
                text = context.getString(R.string.perm_help_intro)
                textSize = 13f
                setTextColor(0xFF555555.toInt())
            },
        )

        root.addView(
            sectionTitle(context, context.getString(R.string.perm_help_diagram_title)),
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(context,14f) },
        )
        root.addView(buildDiagram(context))

        root.addView(
            sectionTitle(context, context.getString(R.string.perm_help_title)),
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(context,14f) },
        )

        val brandTag = (Build.MANUFACTURER + " " + Build.BRAND + " " + Build.MODEL).lowercase()
        val initial = BRANDS.indexOfFirst { it.match(brandTag) }.coerceAtLeast(0)

        val tabs = ArrayList<MaterialButton>(BRANDS.size)
        val rowTop = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val rowBottom = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(context,6f), 0, 0)
        }
        BRANDS.forEachIndexed { index, brand ->
            val btn = MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = context.getString(brand.labelRes)
                textSize = 11f
                isAllCaps = false
                minWidth = 0
                minimumWidth = 0
                setPadding(dp(context,2f), dp(context,2f), dp(context,2f), dp(context,2f))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            tabs.add(btn)
            (if (index < 3) rowTop else rowBottom).addView(btn)
        }
        root.addView(
            rowTop,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(context,8f) },
        )
        root.addView(rowBottom)

        val stepsView = TextView(context).apply {
            textSize = 13f
            setTextColor(0xFF333333.toInt())
            setLineSpacing(dp(context,4f).toFloat(), 1f)
        }
        root.addView(
            stepsView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(context,10f) },
        )

        fun selectBrand(index: Int) {
            tabs.forEachIndexed { i, btn ->
                val on = i == index
                btn.backgroundTintList = if (on) {
                    ColorStateList.valueOf(0xFF1565C0.toInt())
                } else {
                    ColorStateList.valueOf(0xFFF1F3F6.toInt())
                }
                btn.setTextColor(if (on) Color.WHITE else 0xFF555555.toInt())
            }
            val lines = context.getString(BRANDS[index].stepsRes)
                .split('\n')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            stepsView.text = lines.mapIndexed { i, line -> "${i + 1}. $line" }.joinToString("\n\n")
        }
        tabs.forEachIndexed { i, btn -> btn.setOnClickListener { selectBrand(i) } }
        selectBrand(initial)

        root.addView(
            sectionTitle(context, context.getString(R.string.perm_help_fallback_title)),
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(context,16f) },
        )
        root.addView(
            TextView(context).apply {
                text = context.getString(R.string.perm_help_fallback_desc)
                textSize = 12f
                setTextColor(0xFF666666.toInt())
            },
        )
        val adbCmd = context.getString(R.string.perm_help_adb_cmd)
        root.addView(
            TextView(context).apply {
                text = adbCmd
                typeface = Typeface.MONOSPACE
                textSize = 11f
                setTextColor(0xFF263238.toInt())
                setTextIsSelectable(true)
                setPadding(dp(context,10f), dp(context,8f), dp(context,10f), dp(context,8f))
                background = GradientDrawable().apply {
                    setColor(0xFFF4F6F8.toInt())
                    cornerRadius = dp(context,8f).toFloat()
                    setStroke(1, 0xFFDDE3EC.toInt())
                }
            },
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(context,6f) },
        )
        root.addView(
            MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = context.getString(R.string.perm_help_copy_adb)
                textSize = 12f
                isAllCaps = false
                setOnClickListener {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("ADB", adbCmd))
                    context.toastShort(context.getString(R.string.perm_help_copied))
                }
            },
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(context,6f) },
        )

        root.addView(
            TextView(context).apply {
                text = context.getString(R.string.perm_help_other_perms)
                textSize = 12f
                setTextColor(0xFF888888.toInt())
            },
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(context,12f) },
        )

        val scroll = ScrollView(context).apply { addView(root) }
        OverlayDialogs.show(
            context,
            context.getString(R.string.perm_help_title),
            view = scroll,
            positive = context.getString(R.string.perm_help_go_settings),
            negative = context.getString(R.string.got_it),
            onPositive = { A11yController.openSettings(context) },
        )
    }

    private fun sectionTitle(context: Context, text: String): TextView = TextView(context).apply {
        this.text = text
        textSize = 14f
        setTextColor(0xFF1565C0.toInt())
        typeface = Typeface.DEFAULT_BOLD
    }

    /** 纯代码绘制「⋮ → 允许受限制的设置」流程示意，不内嵌含个人信息的系统截图 */
    private fun buildDiagram(context: Context): View {
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context,12f), dp(context,10f), dp(context,12f), dp(context,10f))
            background = GradientDrawable().apply {
                setColor(0xFFF5F7FA.toInt())
                cornerRadius = dp(context,10f).toFloat()
                setStroke(1, 0xFFDDE3EC.toInt())
            }
        }
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(
            TextView(context).apply {
                text = context.getString(R.string.perm_help_diagram_app)
                textSize = 13f
                setTextColor(0xFF333333.toInt())
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        row.addView(
            TextView(context).apply {
                text = "⋮"
                textSize = 18f
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                setPadding(dp(context,4f), dp(context,2f), dp(context,4f), dp(context,2f))
                background = GradientDrawable().apply {
                    setColor(0xFF1565C0.toInt())
                    cornerRadius = dp(context,14f).toFloat()
                }
            },
        )
        card.addView(row)
        card.addView(
            TextView(context).apply {
                text = "▸ " + context.getString(R.string.perm_help_diagram_menu)
                textSize = 13f
                setTextColor(0xFFE65100.toInt())
                typeface = Typeface.DEFAULT_BOLD
            },
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(context,8f) },
        )
        card.addView(
            TextView(context).apply {
                text = context.getString(R.string.perm_help_diagram_after)
                textSize = 11f
                setTextColor(0xFF777777.toInt())
            },
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(context,6f) },
        )
        return card
    }
}
