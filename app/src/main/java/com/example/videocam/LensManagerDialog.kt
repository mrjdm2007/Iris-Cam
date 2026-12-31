package com.example.videocam

import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/** Settings > Lens names and IDs. */
object LensManagerDialog {
    private val SLOTS = listOf("Main 1x", "Wide 0.7x", "Tele 2.7x", "All lenses (auto switch)")

    /** [changed] gets the old and new ID of an edited lens, or nulls when lenses were added, removed or reset. */
    fun show(a: MainActivity, changed: (String?, String?) -> Unit) {
        fun dp(v: Int) = Ui.dp(a, v)
        val box = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), dp(8)) }

        fun full(top: Int) = LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP).apply { topMargin = dp(top) }

        fun heading(t: String) = box.addView(Ui.text(a, t, 11f, Ui.MUTED, bold = true).apply { letterSpacing = 0.12f }, full(16))

        fun button(t: String, color: Int, action: () -> Unit) = Ui.text(a, t, 14f, color, bold = true).apply {
            gravity = Gravity.CENTER
            minimumHeight = dp(48)
            background = Ui.surface(a, Ui.TILE, 16f, Ui.STROKE)
            setOnClickListener { action() }
            Ui.pressFx(this)
        }

        fun card(name: String, note: String, id: String, edit: () -> Unit) {
            val row = LinearLayout(a).apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(60)
                setPadding(dp(16), dp(10), dp(12), dp(10))
                background = Ui.surface(a, Ui.TILE, 18f, Ui.STROKE)
                contentDescription = "$name, ID $id. Tap to edit."
                setOnClickListener { edit() }
            }
            val words = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
            words.addView(Ui.text(a, name, 15f, Ui.TEXT, bold = true))
            words.addView(Ui.text(a, note, 12f, Ui.MUTED))
            row.addView(words, LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
            row.addView(Ui.text(a, "", 13f, Ui.ACCENT, bold = true).apply {
                text = android.text.SpannableStringBuilder("ID $id  ").append(Ui.iconText(a, R.drawable.ic_ui_edit, sizeDp = 14, colour = Ui.ACCENT))
                setPadding(dp(12), dp(6), dp(12), dp(6))
                background = Ui.surface(a, 0, 12f, Ui.ACCENT)
            })
            Ui.pressFx(row)
            box.addView(row, full(8))
        }

        fun status(id: String) = if (a.cam.lensAvailable(id)) "Available on this phone" else "Not available on this phone"

        /** Name + ID form. [name] is null for a built-in lens, which has a fixed name. */
        fun form(title: String, name: String?, id: String, ownId: String?, remove: (() -> Unit)?, save: (String, String) -> Unit) {
            val body = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(8), dp(24), 0) }
            fun field(label: String, value: String, type: Int): EditText {
                body.addView(Ui.text(a, label, 12f, Ui.MUTED), full(8))
                return EditText(a).apply {
                    setText(value)
                    inputType = type
                    setSingleLine()
                    setTextColor(Ui.TEXT)
                    setPadding(dp(14), dp(10), dp(14), dp(10))
                    background = Ui.surface(a, Ui.TILE, 12f, Ui.STROKE)
                    body.addView(this, full(4))
                }
            }
            val nameBox = name?.let { field("Lens name", it, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS) }
            val idBox = field("Camera ID", id, InputType.TYPE_CLASS_NUMBER)
            val b = MaterialAlertDialogBuilder(a).setTitle(title).setView(body)
                .setPositiveButton("Save", null).setNegativeButton("Cancel", null)
            if (remove != null) b.setNeutralButton("Remove") { _, _ -> remove() }
            val d = b.show()
            Ui.sheet(d)
            // set after show() so a wrong entry keeps the form open
            d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val newName = nameBox?.text?.toString()?.trim() ?: ""
                val newId = idBox.text.toString().trim()
                val error = when {
                    nameBox != null && newName.isEmpty() -> "Enter a lens name"
                    newId.isEmpty() -> "Enter a camera ID"
                    newId != ownId && newId in LensStore.allIds() -> "ID $newId is already used by another lens"
                    newId != ownId && !a.cam.lensAvailable(newId) -> "This phone can't open a camera with ID $newId"
                    else -> null
                }
                if (error != null) Toast.makeText(a, error, Toast.LENGTH_SHORT).show()
                else { d.dismiss(); save(newName, newId) }
            }
        }

        fun fill() {
            box.removeAllViews()
            heading("BUILT-IN LENSES")
            listOf(LensStore.main, LensStore.wide, LensStore.tele, LensStore.all).forEachIndexed { slot, id ->
                card(SLOTS[slot], status(id), id) {
                    form(SLOTS[slot], null, id, id, null) { _, newId ->
                        LensStore.setBuiltIn(slot, newId)
                        changed(id, newId)
                        fill()
                    }
                }
            }
            heading("YOUR LENSES")
            if (LensStore.custom.isEmpty()) box.addView(Ui.text(a, "Added lenses show up in Format > Lens.", 12f, Ui.MUTED), full(8))
            LensStore.custom.forEachIndexed { i, lens ->
                card(lens.name, status(lens.id), lens.id) {
                    form("Edit lens", lens.name, lens.id, lens.id, {
                        LensStore.setCustom(LensStore.custom.filterIndexed { n, _ -> n != i })
                        changed(null, null)
                        fill()
                    }) { name, newId ->
                        LensStore.setCustom(LensStore.custom.mapIndexed { n, l -> if (n == i) LensStore.Lens(name, newId) else l })
                        changed(lens.id, newId)
                        fill()
                    }
                }
            }
            box.addView(button("+  Add lens", Ui.ACCENT) {
                form("Add lens", "", "", null, null) { name, id ->
                    LensStore.setCustom(LensStore.custom + LensStore.Lens(name, id))
                    changed(null, null)
                    fill()
                }
            }, full(10))
            box.addView(button("Reset IDs to default", Ui.TEXT) {
                val d = MaterialAlertDialogBuilder(a).setTitle("Reset lens IDs?")
                    .setMessage("Main 0, Wide 2, Tele 3, All lenses 5. Your added lenses are kept unless they use one of these IDs.")
                    .setPositiveButton("Reset") { _, _ ->
                        LensStore.resetIds()
                        changed(null, null)
                        fill()
                    }
                    .setNegativeButton("Cancel", null).show()
                Ui.sheet(d)
            }, full(20))
        }

        fill()
        val d = MaterialAlertDialogBuilder(a).setTitle("Lens names and IDs")
            .setView(ScrollView(a).apply { addView(box) }).setPositiveButton("Done", null).show()
        Ui.sheet(d)
    }
}
