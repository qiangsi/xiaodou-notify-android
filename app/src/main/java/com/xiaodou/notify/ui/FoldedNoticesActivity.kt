package com.xiaodou.notify.ui

import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.xiaodou.notify.XiaodouApp
import com.xiaodou.notify.R
import com.xiaodou.notify.engine.FoldedNoticeStore
import com.xiaodou.notify.util.ThemeHelper

/**
 * v1.7.21 收纳盒详情页。
 *
 * 通知栏的「保护中」汇总只按应用列一行（应用名 + 条数），点进来才展开每个应用的具体通知，
 * 且组内按时间倒序（最新在最上）。这样通知栏不再逐条罗列一大堆，又被点进去时能倒序看全。
 * 只展示 FoldedNoticeStore 里持久化的元数据摘要；正文仍在数据库加密落库，不在此解密展示。
 */
class FoldedNoticesActivity : AppCompatActivity() {

    private val prefs get() = (application as XiaodouApp).prefs

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(ThemeHelper.themeStyle(prefs.themeColor))
        super.onCreate(savedInstanceState)
        title = getString(R.string.folded_detail_title)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ContextCompat.getColor(this@FoldedNoticesActivity, R.color.surface))
            val pad = (16 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        root.addView(container)
        setContentView(ScrollView(this).apply { addView(root) })

        render(container)
    }

    private fun render(container: LinearLayout) {
        container.removeAllViews()
        val groups = FoldedNoticeStore.grouped(this)
        val primary = ContextCompat.getColor(this, R.color.text_primary)
        val secondary = ContextCompat.getColor(this, R.color.text_secondary)
        val tertiary = ContextCompat.getColor(this, R.color.text_tertiary)
        val accent = ContextCompat.getColor(this, R.color.primary)

        container.addView(TextView(this).apply {
            text = getString(R.string.folded_detail_title)
            textSize = 20f
            setTextColor(primary)
            gravity = Gravity.CENTER_VERTICAL
        })
        container.addView(TextView(this).apply {
            text = getString(R.string.folded_detail_hint)
            textSize = 13f
            setTextColor(secondary)
            setPadding(0, (6 * resources.displayMetrics.density).toInt(), 0, (14 * resources.displayMetrics.density).toInt())
        })

        if (groups.isEmpty()) {
            container.addView(TextView(this).apply {
                text = getString(R.string.folded_detail_empty)
                textSize = 15f
                setTextColor(tertiary)
                gravity = Gravity.CENTER
                setPadding(0, (48 * resources.displayMetrics.density).toInt(), 0, 0)
            })
            return
        }

        val density = resources.displayMetrics.density
        groups.forEach { group ->
            // 应用组头：应用名 + 条数，点击展开/收起该应用的通知（默认收起，不在页面上再罗列一遍）
            val header = TextView(this).apply {
                text = getString(R.string.folded_group_header, group.app, group.count)
                textSize = 15f
                setTextColor(accent)
                setPadding(0, (12 * density).toInt(), 0, (10 * density).toInt())
                setOnClickListener {
                    val body = tag as? LinearLayout ?: return@setOnClickListener
                    body.visibility = if (body.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                }
            }
            container.addView(header)

            val body = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                visibility = View.GONE
                setPadding((12 * density).toInt(), 0, 0, (6 * density).toInt())
            }
            // entries 已在 store 内按时间倒序（最新在最上）
            group.entries.forEach { e ->
                val time = FoldedNoticeStore.formatTime(e.time)
                body.addView(TextView(this).apply {
                    text = getString(R.string.folded_group_entry, time, e.title)
                    textSize = 13f
                    setTextColor(primary)
                    setPadding(0, (5 * density).toInt(), 0, (5 * density).toInt())
                })
            }
            header.tag = body
            container.addView(body)
        }
    }
}
