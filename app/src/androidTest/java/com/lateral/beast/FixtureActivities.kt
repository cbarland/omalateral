package com.lateral.beast

import android.app.Activity
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

open class FixtureOneActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val receipts = getSharedPreferences(javaClass.simpleName, MODE_PRIVATE)
        receipts.edit().clear().commit()
        val editor = EditText(this).apply {
            isSingleLine = true
            showSoftInputOnFocus = false
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    receipts.edit().putString("typed", s.toString()).apply()
                }
                override fun afterTextChanged(s: Editable?) = Unit
            })
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(context).apply { text = "Hosted fixture" })
            addView(editor)
            repeat(60) { row ->
                addView(TextView(context).apply { text = "Hosted fixture row ${row + 1}"; textSize = 24f })
            }
        }
        val scrolling = object : ScrollView(this) {
            override fun dispatchGenericMotionEvent(event: android.view.MotionEvent): Boolean {
                if (event.actionMasked == android.view.MotionEvent.ACTION_SCROLL) {
                    val count = receipts.getInt("wheelCount", 0)
                    receipts.edit().putInt("wheelCount", count + 1).apply()
                }
                return super.dispatchGenericMotionEvent(event)
            }
        }.apply {
            addView(content)
            setOnScrollChangeListener { _, _, y, _, _ -> receipts.edit().putInt("scrollY", y).apply() }
        }
        setContentView(scrolling)
        editor.requestFocus()
        receipts.edit().putBoolean("ready", true).apply()
    }
}

class FixtureTwoActivity : FixtureOneActivity()
