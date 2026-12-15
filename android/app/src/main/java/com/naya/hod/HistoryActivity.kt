package com.naya.hod

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.WindowInsets
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

// docs/FEATURES.md: 폰 화면
class HistoryActivity : Activity() {

    companion object {
        const val EXTRA_ID = "id"
        private const val BASE_PADDING = 48
    }

    private lateinit var list: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val dp = resources.displayMetrics.density
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(BASE_PADDING, BASE_PADDING, BASE_PADDING, BASE_PADDING)
            setBackgroundColor(Color.rgb(0x1F, 0x1F, 0x1E))
            addView(TextView(this@HistoryActivity).apply {
                text = "PC 연결 기록"
                textSize = 24f
                setTextColor(Color.WHITE)
                setPadding(0, 0, 0, (16 * dp).toInt())
            })
            addView(TextView(this@HistoryActivity).apply {
                text = "누르면 연결 · 길게 누르면 이름 바꾸기·삭제"
                setTextColor(Color.GRAY)
                setPadding(0, 0, 0, (16 * dp).toInt())
            })
            addView(ScrollView(this@HistoryActivity).apply { addView(list) })
            setOnApplyWindowInsetsListener { v, insets ->
                if (Build.VERSION.SDK_INT >= 30) {
                    val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                    v.setPadding(
                        BASE_PADDING + bars.left,
                        BASE_PADDING + bars.top,
                        BASE_PADDING + bars.right,
                        BASE_PADDING + bars.bottom,
                    )
                } else {
                    @Suppress("DEPRECATION")
                    v.setPadding(
                        BASE_PADDING + insets.systemWindowInsetLeft,
                        BASE_PADDING + insets.systemWindowInsetTop,
                        BASE_PADDING + insets.systemWindowInsetRight,
                        BASE_PADDING + insets.systemWindowInsetBottom,
                    )
                }
                insets
            }
        }
        setContentView(root)
        render()
    }

    private fun render() {
        list.removeAllViews()
        val pcs = SavedPcs.all(this)
        if (pcs.isEmpty()) {
            list.addView(TextView(this).apply {
                text = "아직 없어요. QR로 연결한 PC가 여기에 쌓여요."
                setTextColor(Color.GRAY)
            })
            return
        }
        val dp = resources.displayMetrics.density
        for (pc in pcs) {
            list.addView(TextView(this).apply {
                text = pc.label
                textSize = 18f
                setTextColor(Color.WHITE)
                setPadding(0, (12 * dp).toInt(), 0, (12 * dp).toInt())
                setOnClickListener {
                    setResult(RESULT_OK, Intent().putExtra(EXTRA_ID, pc.id))
                    finish()
                }
                setOnLongClickListener { edit(pc); true }
            })
        }
    }

    private fun edit(pc: SavedPcs.Pc) {
        AlertDialog.Builder(this)
            .setTitle(pc.label)
            .setItems(arrayOf("이름 바꾸기", "삭제")) { _, which ->
                if (which == 0) rename(pc) else {
                    SavedPcs.remove(this, pc.id)
                    render()
                }
            }
            .show()
    }

    private fun rename(pc: SavedPcs.Pc) {
        val input = EditText(this).apply { setText(pc.name); selectAll() }
        AlertDialog.Builder(this)
            .setTitle("이름 바꾸기")
            .setView(input)
            .setPositiveButton("저장") { _, _ ->
                SavedPcs.rename(this, pc.id, input.text.toString())
                render()
            }
            .setNegativeButton("취소", null)
            .show()
    }
}
