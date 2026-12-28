package net.kuafuai.andee.ui

import android.content.Context
import android.graphics.Color
import android.widget.PopupMenu
import android.widget.TextView
import net.kuafuai.andee.R
import net.kuafuai.andee.net.RedbookTaskClient

internal class RedbookServerPicker(
    context: Context,
    private val labels: Context,
    savedEndpoint: String,
    onChange: () -> Unit,
) : TextView(context) {
    private val options = listOf(
        RedbookTaskClient.PRODUCTION_ENDPOINT to R.string.redbook_production_server,
        RedbookTaskClient.DEVELOPMENT_ENDPOINT to R.string.redbook_development_server,
    )
    private var selected = options.indexOfFirst { it.first == savedEndpoint }.coerceAtLeast(0)
    val endpoint: String get() = options[selected].first

    init {
        val horizontalPadding = Glass.dp(context, 14)
        val verticalPadding = Glass.dp(context, 13)
        background = Glass.well(context, Glass.dp(context, 13))
        setPadding(horizontalPadding, verticalPadding, horizontalPadding, verticalPadding)
        setTextColor(Color.parseColor(Glass.TITLE))
        textSize = Glass.Type.BODY
        isFocusable = true
        updateLabel()
        setOnClickListener {
            PopupMenu(context, this).apply {
                options.forEachIndexed { index, (_, label) ->
                    menu.add(0, index, index, labels.getString(label))
                }
                menu.setGroupCheckable(0, true, true)
                menu.findItem(selected).isChecked = true
                setOnMenuItemClickListener { item ->
                    if (selected != item.itemId) {
                        selected = item.itemId
                        updateLabel()
                        onChange()
                    }
                    true
                }
                show()
            }
        }
    }

    private fun updateLabel() {
        contentDescription = labels.getString(options[selected].second)
        text = "${contentDescription} ▾"
    }
}
