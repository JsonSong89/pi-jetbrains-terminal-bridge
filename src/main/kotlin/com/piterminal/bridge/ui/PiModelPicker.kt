package com.piterminal.bridge.ui

import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FontMetrics
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.geom.RoundRectangle2D
import javax.swing.AbstractAction
import javax.swing.DefaultListModel
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.KeyStroke
import javax.swing.ListSelectionModel
import javax.swing.SwingUtilities
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

internal data class PiModelChoice(val provider: String, val id: String, val name: String) {
    val reference: String get() = if (provider.isBlank()) id else "$provider/$id"
    val display: String get() = name.ifBlank { id }
    val rowText: String get() = if (display == reference) display else "$display  ·  $reference"
}

/** Compact model field with a wider, searchable dropdown (fuzzy matches name and provider/id). */
internal class PiModelPicker : JButton() {
    var onChoose: ((PiModelChoice) -> Unit)? = null
    private var choices: List<PiModelChoice> = emptyList()
    private var selectedChoice: PiModelChoice? = null

    init {
        isFocusPainted = false
        isContentAreaFilled = false
        isBorderPainted = false
        isOpaque = false
        isRolloverEnabled = true
        font = JBUI.Fonts.smallFont()
        border = JBUI.Borders.empty()
        margin = JBUI.emptyInsets()
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        preferredSize = Dimension(JBUI.scale(72), JBUI.scale(22))
        minimumSize = Dimension(JBUI.scale(48), JBUI.scale(22))
        addActionListener { if (isEnabled) showPicker() }
        getInputMap(JComponent.WHEN_FOCUSED).put(KeyStroke.getKeyStroke(KeyEvent.VK_DOWN, 0), "show-picker")
        actionMap.put("show-picker", object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent) { if (isEnabled) showPicker() }
        })
    }

    fun setChoices(value: List<PiModelChoice>) {
        choices = value
    }

    fun setSelectedChoice(value: PiModelChoice?) {
        if (selectedChoice != value) {
            selectedChoice = value
            repaint()
        }
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val arc = JBUI.scale(6).toFloat()
            g2.color = if (isEnabled && model.isRollover) JBUI.CurrentTheme.ActionButton.hoverBackground()
            else PiPanelStyle.INPUT_BACKGROUND
            g2.fill(RoundRectangle2D.Float(0f, 0f, width.toFloat(), height.toFloat(), arc, arc))

            val metrics = getFontMetrics(font)
            g2.font = font
            g2.color = if (isEnabled) UIUtil.getLabelForeground() else PiPanelStyle.SECONDARY_TEXT
            val arrowSpace = JBUI.scale(16)
            val textWidth = (width - JBUI.scale(12) - arrowSpace).coerceAtLeast(0)
            val text = elide(selectedChoice?.display?.takeIf { it.isNotBlank() } ?: "Model", metrics, textWidth)
            val baseline = (height - metrics.height) / 2 + metrics.ascent
            g2.drawString(text, JBUI.scale(7), baseline)

            val ax = width - JBUI.scale(10)
            val ay = height / 2
            g2.color = PiPanelStyle.SECONDARY_TEXT
            g2.drawLine(ax - JBUI.scale(3), ay - JBUI.scale(1), ax, ay + JBUI.scale(2))
            g2.drawLine(ax, ay + JBUI.scale(2), ax + JBUI.scale(3), ay - JBUI.scale(1))
        } finally {
            g2.dispose()
        }
    }

    private fun elide(text: String, metrics: FontMetrics, maxWidth: Int): String {
        if (maxWidth <= 0) return ""
        if (metrics.stringWidth(text) <= maxWidth) return text
        var end = text.length
        while (end > 0 && metrics.stringWidth(text.substring(0, end) + "…") > maxWidth) end--
        return if (end <= 0) "…" else text.substring(0, end) + "…"
    }

    private fun showPicker() {
        if (!isEnabled || choices.isEmpty()) return
        val popup = JPopupMenu().apply {
            setFocusable(true)
            layout = BorderLayout()
            border = JBUI.Borders.customLine(PiPanelStyle.DIVIDER, 1, 1, 1, 1)
        }
        val search = JBTextField().apply {
            emptyText.text = "Search models…"
            font = JBUI.Fonts.smallFont()
            border = JBUI.Borders.empty(3, 4)
        }
        val listModel = DefaultListModel<PiModelChoice>()
        val list = JList(listModel).apply {
            font = JBUI.Fonts.smallFont()
            selectionMode = ListSelectionModel.SINGLE_SELECTION
            cellRenderer = ModelRowRenderer()
            background = PiPanelStyle.PANEL_BACKGROUND
            border = JBUI.Borders.empty()
        }
        val scroll = JBScrollPane().apply {
            setViewportView(list)
            border = JBUI.Borders.empty()
            horizontalScrollBarPolicy = javax.swing.ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
        }
        val content = JPanel(BorderLayout()).apply {
            isOpaque = true
            background = PiPanelStyle.PANEL_BACKGROUND
            border = JBUI.Borders.empty(4)
            add(search, BorderLayout.NORTH)
            add(scroll, BorderLayout.CENTER)
        }

        fun filter(query: String, preferred: PiModelChoice?) {
            val ranked = choices.mapIndexedNotNull { index, choice ->
                fuzzyScore(query, "${choice.display} ${choice.reference}")?.let { score -> Triple(choice, score, index) }
            }.sortedWith(compareByDescending<Triple<PiModelChoice, Int, Int>> { it.second }.thenBy { it.third })
            listModel.clear()
            ranked.forEach { listModel.addElement(it.first) }
            if (listModel.size == 0) return
            val items = (0 until listModel.size).map { listModel.getElementAt(it) }
            val selected = preferred?.let { wanted -> items.firstOrNull { it == wanted } } ?: items.first()
            list.setSelectedValue(selected, true)
            list.ensureIndexIsVisible(list.selectedIndex)
        }

        fun choose(choice: PiModelChoice) {
            popup.isVisible = false
            onChoose?.invoke(choice)
        }

        fun move(delta: Int) {
            if (listModel.size == 0) return
            val current = list.selectedIndex
            val next = if (current < 0) 0 else (current + delta).coerceIn(0, listModel.size - 1)
            list.selectedIndex = next
            list.ensureIndexIsVisible(next)
        }

        fun bind(key: Int, name: String, action: () -> Unit) {
            search.getInputMap(JComponent.WHEN_FOCUSED).put(KeyStroke.getKeyStroke(key, 0), name)
            search.actionMap.put(name, object : AbstractAction() {
                override fun actionPerformed(e: ActionEvent) = action()
            })
        }

        bind(KeyEvent.VK_DOWN, "next-model") { move(1) }
        bind(KeyEvent.VK_UP, "previous-model") { move(-1) }
        bind(KeyEvent.VK_ENTER, "choose-model") {
            val picked = list.selectedValue ?: if (listModel.size > 0) listModel.getElementAt(0) else null
            if (picked != null) choose(picked)
        }
        bind(KeyEvent.VK_ESCAPE, "close-model-picker") { popup.isVisible = false }
        search.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) = filter(search.text, null)
            override fun removeUpdate(e: DocumentEvent) = filter(search.text, null)
            override fun changedUpdate(e: DocumentEvent) = filter(search.text, null)
        })
        list.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (!SwingUtilities.isLeftMouseButton(e)) return
                val index = list.locationToIndex(e.point)
                if (index < 0 || index >= listModel.size) return
                val bounds = list.getCellBounds(index, index) ?: return
                if (!bounds.contains(e.point)) return
                list.selectedIndex = index
                choose(listModel.getElementAt(index))
            }
        })

        filter("", selectedChoice)
        val metrics = list.getFontMetrics(JBUI.Fonts.smallFont())
        val widest = choices.maxOf { metrics.stringWidth(it.rowText) }
        val popupWidth = maxOf(JBUI.scale(280), preferredSize.width,
            (widest + JBUI.scale(40)).coerceAtMost(JBUI.scale(460)))
        val rowHeight = maxOf(JBUI.scale(22), metrics.height + JBUI.scale(6))
        val rows = minOf(choices.size, 10).coerceAtLeast(1)
        val listHeight = rowHeight * rows
        val searchHeight = search.preferredSize.height.coerceAtLeast(JBUI.scale(24))
        val popupHeight = searchHeight + listHeight + JBUI.scale(16)
        scroll.preferredSize = Dimension(popupWidth, listHeight)
        content.preferredSize = Dimension(popupWidth, popupHeight)
        popup.add(content)
        popup.setPopupSize(popupWidth, popupHeight)
        popup.show(this, 0, -popupHeight - JBUI.scale(2))
        SwingUtilities.invokeLater {
            if (popup.isVisible) {
                search.requestFocusInWindow()
                search.selectAll()
            }
        }
    }

    private fun fuzzyScore(query: String, text: String): Int? {
        val needle = query.trim().lowercase()
        if (needle.isEmpty()) return 0
        val haystack = text.lowercase()
        val direct = haystack.indexOf(needle)
        if (direct >= 0) return 1000 - direct
        var at = 0
        var score = 0
        var last = -1
        for (index in haystack.indices) {
            if (at < needle.length && haystack[index] == needle[at]) {
                score += if (last == index - 1) 12 else 2
                last = index
                at++
            }
        }
        return if (at == needle.length) score else null
    }

    private class ModelRowRenderer : javax.swing.ListCellRenderer<PiModelChoice> {
        private val label = JLabel()

        override fun getListCellRendererComponent(
            list: JList<out PiModelChoice>?, value: PiModelChoice?, index: Int, isSelected: Boolean, cellHasFocus: Boolean
        ): Component {
            label.font = JBUI.Fonts.smallFont()
            label.border = JBUI.Borders.empty(2, 6)
            label.isOpaque = isSelected
            if (isSelected && list != null) {
                label.background = list.selectionBackground
                label.foreground = list.selectionForeground
            } else {
                label.background = list?.background
                label.foreground = list?.foreground ?: label.foreground
            }
            label.text = value?.rowText.orEmpty()
            label.toolTipText = value?.let { "${it.reference} · ${it.display}" }
            return label
        }
    }
}
