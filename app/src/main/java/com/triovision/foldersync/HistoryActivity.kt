package com.triovision.foldersync

import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.text.format.DateFormat
import android.text.format.Formatter
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.util.Date

/** Shows the saved log of every sync run (newest first). Built in code - no extra layout files. */
class HistoryActivity : AppCompatActivity() {

    private lateinit var list: LinearLayout

    private fun dp(v: Int) = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics
    ).toInt()

    private fun tv(text: String, size: Float, color: String, bold: Boolean = false) = TextView(this).apply {
        this.text = text
        textSize = size
        setTextColor(Color.parseColor(color))
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#080C14"))
            setPadding(dp(16), dp(36), dp(16), dp(8))
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val back = tv("←", 22f, "#F8FAFC", true).apply {
            setPadding(0, 0, dp(14), 0)
            setOnClickListener { finish() }
        }
        val title = tv("Sync History", 20f, "#F8FAFC", true).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val clear = tv("Clear", 14f, "#F87171", true).apply {
            setPadding(dp(10), dp(8), dp(4), dp(8))
            setOnClickListener {
                MaterialAlertDialogBuilder(this@HistoryActivity)
                    .setTitle("Clear history?")
                    .setMessage("All saved sync logs will be deleted.")
                    .setPositiveButton("Clear") { _, _ -> SyncHistory.clear(this@HistoryActivity); render() }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }
        header.addView(back); header.addView(title); header.addView(clear)
        root.addView(header)

        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            setPadding(0, dp(12), 0, dp(12))
            clipToPadding = false
            addView(list)
        }
        root.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    private fun render() {
        list.removeAllViews()
        val items = SyncHistory.all(this)
        if (items.isEmpty()) {
            list.addView(tv("No sync history yet.\nEvery finished sync (success, problem or error) is saved here.", 14f, "#94A3B8").apply {
                setPadding(0, dp(40), 0, 0)
                gravity = Gravity.CENTER
            })
            return
        }
        for (e in items) list.addView(card(e))
    }

    private fun card(e: HistoryEntry): View {
        val (label, color) = when (e.status) {
            "SUCCESS" -> "✓ Success" to "#34D399"
            "PROBLEMS" -> "⚠ Problems" to "#FBBF24"
            "CANCELLED" -> "■ Cancelled" to "#94A3B8"
            else -> "✕ Failed" to "#F87171"
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_obsidian_card)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }

        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        top.addView(tv(label, 14f, color, true).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        val whenText = DateFormat.format("dd MMM yyyy, hh:mm a", Date(e.time)).toString()
        top.addView(tv("${e.source} · $whenText", 11f, "#94A3B8"))
        card.addView(top)

        card.addView(tv(e.message, 13f, "#E2E8F0").apply { setPadding(0, dp(6), 0, 0) })

        val meta = buildString {
            append("${e.files} file(s)")
            if (e.failed > 0) append(" · ${e.failed} failed")
            if (e.bytes > 0) append(" · ${Formatter.formatFileSize(this@HistoryActivity, e.bytes)}")
            if (e.durationSec > 0) append(" · ${formatTime(e.durationSec.toDouble())}")
        }
        card.addView(tv(meta, 11.5f, "#94A3B8").apply { setPadding(0, dp(6), 0, 0) })
        if (e.destination.isNotEmpty()) {
            card.addView(tv("☁ ${e.destination}", 11.5f, "#64748B").apply { setPadding(0, dp(2), 0, 0) })
        }

        if (e.details.isNotEmpty()) {
            val details = tv(e.details.joinToString("\n"), 11f, "#94A3B8").apply {
                typeface = Typeface.MONOSPACE
                setTextIsSelectable(true)
                visibility = View.GONE
                setPadding(0, dp(6), 0, 0)
            }
            val toggle = tv("Show details (${e.details.size})", 12f, "#22D3EE", true).apply {
                setPadding(0, dp(8), 0, 0)
                setOnClickListener {
                    val show = details.visibility != View.VISIBLE
                    details.visibility = if (show) View.VISIBLE else View.GONE
                    text = if (show) "Hide details" else "Show details (${e.details.size})"
                }
            }
            card.addView(toggle)
            card.addView(details)
        }
        return card
    }
}
