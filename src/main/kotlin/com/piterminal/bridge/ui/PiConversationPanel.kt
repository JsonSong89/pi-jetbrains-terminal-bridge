package com.piterminal.bridge.ui

import com.intellij.icons.AllIcons
import com.intellij.ide.dnd.FileCopyPasteUtil
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CustomShortcutSet
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.colors.EditorColorsListener
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.JBColor
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.PopupHandler
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.awt.datatransfer.Transferable
import java.awt.datatransfer.Clipboard
import com.piterminal.bridge.PiBridgeUi
import com.piterminal.bridge.PiFileRefs
import com.piterminal.bridge.conversations.PiConversation
import com.piterminal.bridge.conversations.PiConversationService
import com.piterminal.bridge.conversations.PiUserMessage
import com.piterminal.bridge.conversations.PiConversationService.ChangeKind
import com.piterminal.bridge.settings.PiSettings
import javax.swing.TransferHandler
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Point
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseMotionAdapter
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.IdentityHashMap
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.DefaultComboBoxModel
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.KeyStroke
import javax.swing.ScrollPaneConstants
import javax.swing.SwingUtilities
import javax.swing.ToolTipManager
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.event.PopupMenuEvent
import javax.swing.event.PopupMenuListener
import javax.swing.plaf.basic.ComboPopup

/**
 * Right-side conversation manager: history dropdown, user send log, draft input.
 */
class PiConversationPanel(private val project: Project) : SimpleToolWindowPanel(true, true), Disposable {

    private val conversations = PiConversationService.getInstance(project)
    private val combo = ComboBox<PiConversation>()
    private val statusLabel = PiPanelStyle.statusLabel()
    private val branchCountLabel = PiPanelStyle.footerCaption().apply { isVisible = false }
    private val historyList = JPanel()
    private val historyScroll = JBScrollPane()
    private val messageRail = PiMessageRail()
    private val historyCards = mutableListOf<PiHistoryCard>()
    private val historyMessages = mutableListOf<PiUserMessage>()

    /** Messages the user expanded; identity-keyed because messages have no id. */
    private val expandedMessages: MutableSet<PiUserMessage> =
        Collections.newSetFromMap(IdentityHashMap<PiUserMessage, Boolean>())
    private val inputArea = JBTextArea()
    private val sendButton = PiPanelStyle.primaryButton("Send")
    private val copyInputButton = PiPanelStyle.iconButton(AllIcons.Actions.Copy, "Copy input to clipboard") {
        copyInputToClipboard()
    }
    private val copyWorkspaceButton = PiPanelStyle.iconButton(AllIcons.General.OpenDisk, "Append open workspace files to input") {
        appendOpenWorkspaceFiles()
    }
    private val modelPicker = PiModelPicker()
    private val thinkingCombo = ComboBox<String>()
    private var thinkingComboOptions: List<String> = emptyList()
    private val timeFormat = SimpleDateFormat("HH:mm")
    private companion object {
        const val COMBO_DELETE_HIT_PX = 28
        const val COLLAPSE_CHARS = 480
        const val COLLAPSED_ROWS = 4
        const val LONG_TEXT_CHARS = 20_000
        const val LONG_TEXT_ROWS = 200
        const val RAIL_TOOLTIP_CHARS = 30
    }


    private class SettingComboRenderer<T> : javax.swing.ListCellRenderer<T> {
        private val label = JLabel()

        override fun getListCellRendererComponent(
            list: JList<out T>?, value: T?, index: Int, isSelected: Boolean, cellHasFocus: Boolean
        ): Component {
            label.font = JBUI.Fonts.smallFont()
            label.border = JBUI.Borders.empty(1, 4)
            label.isOpaque = isSelected
            if (isSelected && list != null) {
                label.background = list.selectionBackground
                label.foreground = list.selectionForeground
            } else {
                label.background = list?.background
                label.foreground = list?.foreground ?: label.foreground
            }
            when (value) {
                is String -> {
                    label.text = value
                    label.toolTipText = value
                }
                else -> {
                    label.text = ""
                    label.toolTipText = null
                }
            }
            return label
        }
    }

    /** Cache key that decides whether the history cards have to be rebuilt. */
    private var historySignature: Any? = null
    private var historyConversationId: String? = null
    private var historyLayoutGeneration = 0
    private var remeasureGeneration = 0
    private var navigationTargetIndex: Int? = null
    private var expectedProgrammaticScrollValue: Int? = null
    private var programmaticScroll = false
    private var remeasurePending = false
    private var syncing = false
    private var suppressComboAction = false
    private var comboDeleteHoverIndex = -1
    private var reopenComboPopup = false
    private var deletingFromCombo = false
    @Volatile
    private var disposed = false

    private val listener = PiConversationService.Listener { event ->
        SwingUtilities.invokeLater {
            if (disposed) return@invokeLater
            refreshUi(event.kind)
            if (event.kind == ChangeKind.DRAFT_APPENDED) {
                inputArea.requestFocusInWindow()
                inputArea.caretPosition = inputArea.document.length
            } else if (event.kind == ChangeKind.FOCUS_INPUT) {
                inputArea.requestFocusInWindow()
            }
        }
    }

    private val settingsListener = PiSettings.ChangeListener {
        SwingUtilities.invokeLater {
            if (!disposed) applyConversationFont()
        }
    }

    init {
        conversations.addListener(listener)
        PiSettings.getInstance().addChangeListener(settingsListener)
        ApplicationManager.getApplication().messageBus.connect(this)
            .subscribe(EditorColorsManager.TOPIC, EditorColorsListener {
                SwingUtilities.invokeLater {
                    if (!disposed) applyConversationFont()
                }
            })
        setContent(buildUi())
        messageRail.onJump = { index ->
            navigationTargetIndex = index
            jumpToMessage(index)
        }
        messageRail.titleProvider = { index -> railTitle(index) }
        applyConversationFont()
        refreshUi()
    }

    private fun buildUi(): JPanel {
        combo.renderer = ConversationComboRenderer()
            combo.addPopupMenuListener(object : PopupMenuListener {
            override fun popupMenuWillBecomeVisible(e: PopupMenuEvent) {
                installComboDeleteClickHandler()
                SwingUtilities.invokeLater { installComboDeleteClickHandler() }
            }
            override fun popupMenuWillBecomeInvisible(e: PopupMenuEvent) {
                comboDeleteHoverIndex = -1
            }
            override fun popupMenuCanceled(e: PopupMenuEvent) {
                comboDeleteHoverIndex = -1
            }
        })
        combo.addActionListener {
            if (syncing || suppressComboAction) return@addActionListener
            val selected = combo.selectedItem as? PiConversation ?: return@addActionListener
            persistDraft()
            conversations.setActive(selected.id)
        }

        val toolbar = ActionManager.getInstance().createActionToolbar(
            "PiConversationsToolbar",
            DefaultActionGroup().apply {
                add(NewConversationAction())
                add(RenameConversationAction())
                add(DeleteConversationAction())
                add(RecoverOperationAction())
                add(RestoreTextAction())
                addSeparator()
                add(CheckTerminalAction())
                add(FocusTerminalAction())
            },
            true
        )
        toolbar.targetComponent = this

        val top = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
            border = PiPanelStyle.headerBarBorder
            add(combo, BorderLayout.CENTER)
            add(toolbar.component, BorderLayout.EAST)
        }

        val header = JPanel(BorderLayout()).apply {
            border = PiPanelStyle.headerBorder
            add(top, BorderLayout.NORTH)
            add(statusLabel, BorderLayout.SOUTH)
        }

        historyList.apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
        }
        historyScroll.apply {
            setViewportView(historyList)
            verticalScrollBarPolicy = ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED
            horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
            minimumSize = Dimension(0, JBUI.scale(80))
        }
        // No right inset: the message rail sits right next to the scroll bar.
        PiPanelStyle.styleHistoryScroll(historyScroll)
        historyScroll.viewport.addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent) = scheduleRemeasure()
        })
        historyScroll.verticalScrollBar.addAdjustmentListener {
            if (!disposed) {
                val expected = expectedProgrammaticScrollValue
                if (!programmaticScroll && expected != null && it.value != expected) {
                    expectedProgrammaticScrollValue = null
                    navigationTargetIndex = null
                } else if (!programmaticScroll && expected == null) {
                    navigationTargetIndex = null
                }
                updateRail()
            }
        }
        installHistoryKeyBindings()

        inputArea.apply {
            putClientProperty(PiBridgeUi.PROMPT_FOCUS_PROPERTY, true)
            lineWrap = true
            wrapStyleWord = true
            emptyText.text = "Message the active conversation…"
            document.addDocumentListener(object : DocumentListener {
                override fun insertUpdate(e: DocumentEvent) = persistDraft()
                override fun removeUpdate(e: DocumentEvent) = persistDraft()
                override fun changedUpdate(e: DocumentEvent) = persistDraft()
            })
            val enter = KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0)
            val ctrlEnter = KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, InputEvent.CTRL_DOWN_MASK)
            val shiftEnter = KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, InputEvent.SHIFT_DOWN_MASK)
            for (map in listOf(
                getInputMap(JComponent.WHEN_FOCUSED),
                getInputMap(JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT)
            )) {
                map.put(enter, "pi-enter")
                map.put(ctrlEnter, "pi-ctrl-enter")
                map.put(shiftEnter, "insert-break")
            }
            actionMap.put("pi-enter", object : javax.swing.AbstractAction() {
                override fun actionPerformed(e: java.awt.event.ActionEvent) {
                    if (PiSettings.getInstance().state.sendWithCtrlEnter) {
                        inputArea.replaceSelection("\n")
                    } else {
                        sendDraft()
                    }
                }
            })
            actionMap.put("pi-ctrl-enter", object : javax.swing.AbstractAction() {
                override fun actionPerformed(e: java.awt.event.ActionEvent) {
                    sendDraft()
                }
            })
        }
        // IdeEventQueue handles keymap actions before Swing InputMap; bind
        // Ctrl+Enter on this component so the IDE does not swallow it.
        object : AnAction(), DumbAware {
            override fun actionPerformed(e: AnActionEvent) {
                sendDraft()
            }
        }.registerCustomShortcutSet(
            CustomShortcutSet(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, InputEvent.CTRL_DOWN_MASK)),
            inputArea,
            this
        )
        installInputContextMenu()
        installInputFileDrop()

        sendButton.addActionListener { sendDraft() }

        configureSettingCombo(thinkingCombo)
        thinkingCombo.addActionListener { onThinkingSelected() }
        modelPicker.onChoose = { choice -> onModelSelected(choice) }

        val footerActions = PiPanelStyle.row(FlowLayout.RIGHT, copyInputButton, sendButton)
        val inputFooter = JPanel(PiInputFooterLayout(
            copyWorkspaceButton, modelPicker, thinkingCombo, branchCountLabel, footerActions
        )).apply {
            isOpaque = false
            border = PiPanelStyle.inputFooterBorder
            add(copyWorkspaceButton)
            add(modelPicker)
            add(thinkingCombo)
            add(branchCountLabel)
            add(footerActions)
        }
        val inputScroll = JBScrollPane(inputArea)
        PiPanelStyle.styleInputEditor(inputArea, inputScroll)

        val inputPanel = JPanel(BorderLayout()).apply {
            border = PiPanelStyle.inputPanelBorder
            preferredSize = Dimension(0, JBUI.scale(350))
            minimumSize = Dimension(0, JBUI.scale(140))
            add(PiInputSurface(inputArea, inputScroll, inputFooter), BorderLayout.CENTER)
        }

        val historyPanel = JPanel(BorderLayout()).apply {
            minimumSize = Dimension(0, JBUI.scale(80))
            add(historyScroll, BorderLayout.CENTER)
            add(messageRail, BorderLayout.EAST)
        }
        messageRail.isVisible = false

        val splitter = OnePixelSplitter(true, 0.52f).apply {
            firstComponent = historyPanel
            secondComponent = inputPanel
            setHonorComponentsMinimumSize(true)
        }

        return JPanel(BorderLayout()).apply {
            add(header, BorderLayout.NORTH)
            add(splitter, BorderLayout.CENTER)
        }
    }

    private fun refreshUi(kind: ChangeKind? = null) {
        var reopen = false
        syncing = true
        try {
            val items = conversations.all()
            val active = conversations.active()
            val keepPopup = reopenComboPopup && combo.isPopupVisible
            reopen = reopenComboPopup && items.isNotEmpty()
            reopenComboPopup = false
            val existing = combo.model as? DefaultComboBoxModel<PiConversation>
            if (keepPopup && existing != null) {
                val nextIds = items.map { it.id }.toSet()
                var i = 0
                while (i < existing.size) {
                    if (existing.getElementAt(i).id !in nextIds) existing.removeElementAt(i)
                    else i++
                }
                existing.selectedItem = active
            } else {
                val model = DefaultComboBoxModel<PiConversation>()
                items.forEach { model.addElement(it) }
                combo.model = model
                combo.selectedItem = active
            }
            combo.isEnabled = items.isNotEmpty()

            refreshHistory(active, kind)

            if (inputArea.text != (active?.draft ?: "")) {
                inputArea.text = active?.draft ?: ""
            }

            val alive = active != null && conversations.isTerminalAlive(active.id)
            val working = active != null && conversations.isAgentWorking(active.id)
            val operationStatus = active?.let { conversations.operationStatus(it.id) }
            when {
                active == null -> PiPanelStyle.applyStatus(statusLabel, "No active conversation", PiStatusTone.CLOSED)
                operationStatus != null -> PiPanelStyle.applyStatus(statusLabel, operationStatus, PiStatusTone.ATTENTION)
                conversations.hasDeferredSend(active.id) -> PiPanelStyle.applyStatus(statusLabel, "Starting Pi…", PiStatusTone.RUNNING)
                working -> PiPanelStyle.applyStatus(statusLabel, "Agent working", PiStatusTone.WORKING)
                alive -> PiPanelStyle.applyStatus(statusLabel, "Terminal running", PiStatusTone.RUNNING)
                else -> PiPanelStyle.applyStatus(statusLabel, "Terminal closed", PiStatusTone.CLOSED)
            }
            val hasActive = active != null
            sendButton.isEnabled = hasActive && !conversations.hasPendingOperation(active!!.id)
            val counts = active?.let { conversations.branchCounts(it.id) }
            if (counts == null) {
                branchCountLabel.isVisible = false
                branchCountLabel.text = ""
                branchCountLabel.toolTipText = null
            } else {
                branchCountLabel.isVisible = true
                branchCountLabel.text = "${counts.users}/${counts.model}"
                branchCountLabel.toolTipText =
                    "Active Pi branch · ${counts.users} user messages · ${counts.model} assistant/tool entries"
            }
            copyInputButton.isEnabled = hasActive
            copyWorkspaceButton.isEnabled = hasActive
            inputArea.isEnabled = hasActive
            refreshSettingCombos(active)
            applyConversationFont()
        } finally {
            syncing = false
        }
        if (reopen) {
            SwingUtilities.invokeLater {
                if (!disposed && combo.itemCount > 0) combo.showPopup()
            }
        }
    }

    private fun <T> configureSettingCombo(combo: ComboBox<T>) {
        combo.font = JBUI.Fonts.smallFont()
        combo.border = JBUI.Borders.empty(0, 2)
        combo.isOpaque = false
        combo.maximumRowCount = 24
        combo.renderer = SettingComboRenderer<T>()
        combo.preferredSize = Dimension(JBUI.scale(72), JBUI.scale(22))
        combo.minimumSize = Dimension(JBUI.scale(48), JBUI.scale(22))
    }

    private fun fitSettingCombo(combo: ComboBox<*>, text: String, minWidth: Int, maxWidth: Int) {
        val metrics = combo.getFontMetrics(combo.font)
        val width = (metrics.stringWidth(text) + JBUI.scale(48))
            .coerceIn(JBUI.scale(minWidth), JBUI.scale(maxWidth))
        if (combo.preferredSize.width != width) {
            combo.preferredSize = Dimension(width, JBUI.scale(22))
            combo.revalidate()
        }
    }

    private fun fitModelPicker(text: String) {
        val metrics = modelPicker.getFontMetrics(modelPicker.font)
        val width = (metrics.stringWidth(text) + JBUI.scale(36))
            .coerceIn(JBUI.scale(60), JBUI.scale(118))
        if (modelPicker.preferredSize.width != width) {
            modelPicker.preferredSize = Dimension(width, JBUI.scale(22))
            modelPicker.revalidate()
        }
    }

    private fun refreshSettingCombos(active: PiConversation?) {
        val snapshot = active?.let { conversations.currentSnapshot(it.id) }
        val available = snapshot != null && active != null && conversations.canChangeSessionSettings(active.id)
        val locked = active != null && conversations.hasPendingOperation(active.id)
        val enabled = available && !locked

        val currentModel = snapshot?.model.orEmpty()
        val models = mutableListOf<PiModelChoice>()
        snapshot?.models()?.forEach { models.add(PiModelChoice(it.provider, it.id, it.name)) }
        if (currentModel.isNotBlank() && models.none { it.reference == currentModel }) {
            val slash = currentModel.indexOf('/')
            models.add(0, if (slash > 0) {
                PiModelChoice(currentModel.substring(0, slash), currentModel.substring(slash + 1), currentModel)
            } else PiModelChoice("", currentModel, currentModel))
        }
        val selectedModel = models.firstOrNull { it.reference == currentModel }
        modelPicker.setChoices(models)
        modelPicker.setSelectedChoice(selectedModel)
        fitModelPicker(selectedModel?.display.orEmpty())
        modelPicker.isEnabled = enabled && models.isNotEmpty()
        modelPicker.toolTipText = when {
            active == null -> "No active conversation"
            snapshot == null -> "Waiting for the Pi session snapshot"
            !available -> "Update Pi Terminal Bridge and restart the Pi terminal to change the model"
            locked -> "An operation is pending; wait for its result before changing the model"
            else -> "Current model · ${currentModel.ifBlank { "none" }} — click to search models"
        }

        val currentLevel = snapshot?.thinkingLevel.orEmpty()
        val levels = (snapshot?.thinkingLevels ?: emptyList()).toMutableList()
        if (currentLevel.isNotBlank() && currentLevel !in levels) levels.add(0, currentLevel)
        if (thinkingComboOptions != levels) {
            thinkingComboOptions = levels
            thinkingCombo.removeAllItems()
            levels.forEach { thinkingCombo.addItem(it) }
        }
        if (currentLevel.isNotBlank() && thinkingCombo.selectedItem != currentLevel) thinkingCombo.selectedItem = currentLevel
        else if (currentLevel.isBlank() && thinkingCombo.selectedItem != null) thinkingCombo.selectedItem = null
        fitSettingCombo(thinkingCombo, currentLevel, 68, 112)
        thinkingCombo.isEnabled = enabled && levels.size > 1
        thinkingCombo.toolTipText = when {
            active == null -> "No active conversation"
            snapshot == null -> "Waiting for the Pi session snapshot"
            !available -> "Update Pi Terminal Bridge and restart the Pi terminal to change the thinking level"
            locked -> "An operation is pending; wait for its result before changing the thinking level"
            levels.size <= 1 -> "The current model does not support thinking levels"
            else -> "Thinking level · ${currentLevel.ifBlank { "none" }}"
        }
    }

    private fun onModelSelected(choice: PiModelChoice) {
        val active = conversations.active() ?: return
        val snapshot = conversations.currentSnapshot(active.id) ?: return
        if (choice.reference == snapshot.model) return
        conversations.setConversationModel(active.id, choice.provider, choice.id)
        SwingUtilities.invokeLater { if (!disposed) refreshUi(ChangeKind.STATE) }
    }

    private fun onThinkingSelected() {
        if (syncing) return
        val active = conversations.active() ?: return
        val level = thinkingCombo.selectedItem as? String ?: return
        val snapshot = conversations.currentSnapshot(active.id) ?: return
        if (level == snapshot.thinkingLevel) return
        conversations.setConversationThinkingLevel(active.id, level)
        SwingUtilities.invokeLater { if (!disposed) refreshUi(ChangeKind.STATE) }
    }

    private fun applyConversationFont() {
        val settings = PiSettings.getInstance()
        val font = settings.conversationFont()
        inputArea.font = settings.inputFont()
        var rowsDirty = false
        for (card in historyCards) {
            if (card.body.font != font) {
                card.body.font = font
                rowsDirty = true
            }
        }
        if (rowsDirty) remeasureHistory(forceLayout = true)
    }

    /**
     * Labels refresh on every event; history cards are rebuilt only when the
     * message set actually changed. `STATE` (agent working/idle, model swap)
     * must not rebuild: it would drop the scroll anchor and the expand state
     * right when the user is looking back at older messages.
     */
    private fun refreshHistory(conversation: PiConversation?, kind: ChangeKind?) {
        if (kind == ChangeKind.STATE) {
            updateRail()
            return
        }
        val signature = messagesSignature(conversation)
        val conversationChanged = conversation?.id != historyConversationId
        if (conversationChanged) expandedMessages.clear()
        val signatureChanged = signature != historySignature
        if (!conversationChanged && !signatureChanged && kind != ChangeKind.SENT) {
            updateRail()
            return
        }
        // Both are meaningless once the rebuild has happened.
        val stickToBottom = conversationChanged || kind == ChangeKind.SENT || isNearBottom()
        val anchor = if (stickToBottom) null else captureAnchor()
        navigationTargetIndex = null
        rebuildHistory(conversation, stickToBottom, anchor)
        historySignature = signature
        historyConversationId = conversation?.id
    }

    private class MessagesSignature(
        private val conversationId: String,
        private val size: Int,
        private val lastMessage: PiUserMessage?
    ) {
        override fun equals(other: Any?): Boolean =
            other is MessagesSignature &&
                conversationId == other.conversationId &&
                size == other.size &&
                lastMessage === other.lastMessage

        override fun hashCode(): Int =
            31 * (31 * conversationId.hashCode() + size) + System.identityHashCode(lastMessage)
    }

    private fun messagesSignature(conversation: PiConversation?): Any =
        conversation?.let {
            MessagesSignature(it.id, it.messages.size, it.messages.lastOrNull())
        } ?: "none"

    private fun isNearBottom(): Boolean {
        val bar = historyScroll.verticalScrollBar
        val max = bar.maximum - bar.visibleAmount
        if (max <= 0) return true
        return bar.value >= max - historyScroll.viewport.extentSize.height / 4
    }

    private data class MessagePosition(val message: PiUserMessage, val viewportTopOffset: Int)

    private class HistoryTextArea(text: String) : JBTextArea(text) {
        private fun fixedTextHeight(): Int {
            val textInsets = insets
            val lineHeight = rowHeight
            return rows.coerceAtLeast(1) * lineHeight + textInsets.top + textInsets.bottom
        }

        override fun getPreferredSize(): Dimension = Dimension(0, fixedTextHeight())

        override fun getMinimumSize(): Dimension = Dimension(0, fixedTextHeight())

        override fun getMaximumSize(): Dimension = Dimension(Int.MAX_VALUE, fixedTextHeight())
    }

    private data class ScrollAnchor(
        val message: PiUserMessage?,
        val offset: Int,
        val next: MessagePosition? = null,
        val previous: MessagePosition? = null,
        val fromBottom: Boolean = false
    )

    private fun captureAnchor(): ScrollAnchor {
        val viewY = historyScroll.viewport.viewPosition.y
        val index = historyCards.indexOfFirst { it.y + it.height > viewY }
        if (index < 0) return ScrollAnchor(null, viewY)
        val offset = viewY - historyCards[index].y
        val next = historyMessages.getOrNull(index + 1)?.let {
            MessagePosition(it, historyCards[index + 1].y - viewY)
        }
        val previous = historyMessages.getOrNull(index - 1)?.let {
            MessagePosition(it, historyCards[index - 1].y - viewY)
        }
        return ScrollAnchor(
            message = historyMessages.getOrNull(index),
            offset = offset,
            next = next,
            previous = previous
        )
    }

    private fun captureBottomAnchor(message: PiUserMessage, card: JComponent): ScrollAnchor {
        val viewY = historyScroll.viewport.viewPosition.y
        return ScrollAnchor(message, card.y + card.height - viewY, fromBottom = true)
    }

    private fun restoreAnchor(anchor: ScrollAnchor) {
        fun restore(position: MessagePosition): Boolean {
            val index = historyMessages.indexOfFirst { it === position.message }
            val card = historyCards.getOrNull(index) ?: return false
            scrollToY(card.y - position.viewportTopOffset)
            return true
        }

        val message = anchor.message
        if (message == null) {
            scrollToY(anchor.offset)
            return
        }
        val index = historyMessages.indexOfFirst { it === message }
        val card = historyCards.getOrNull(index)
        if (card != null) {
            val y = if (anchor.fromBottom) card.y + card.height - anchor.offset else card.y + anchor.offset
            scrollToY(y)
            return
        }
        if (anchor.next?.let(::restore) == true) return
        if (anchor.previous?.let(::restore) == true) return
        scrollToBottom()
    }

    private fun scrollToY(y: Int) {
        val viewport = historyScroll.viewport
        val max = (historyList.height - viewport.extentSize.height).coerceAtLeast(0)
        val target = y.coerceIn(0, max)
        programmaticScroll = true
        try {
            viewport.viewPosition = Point(0, target)
        } finally {
            expectedProgrammaticScrollValue = historyScroll.verticalScrollBar.value
            programmaticScroll = false
        }
    }

    private fun scrollToBottom() {
        val bar = historyScroll.verticalScrollBar
        programmaticScroll = true
        try {
            bar.value = bar.maximum
        } finally {
            expectedProgrammaticScrollValue = bar.value
            programmaticScroll = false
        }
    }

    private fun rebuildHistory(conversation: PiConversation?, stickToBottom: Boolean, anchor: ScrollAnchor?) {
        val generation = ++historyLayoutGeneration
        historyList.removeAll()
        historyCards.clear()
        historyMessages.clear()
        val messages = conversation?.messages.orEmpty()
        pruneExpandedState(messages)
        if (messages.isEmpty()) {
            historyList.add(Box.createVerticalGlue())
            historyList.add(PiPanelStyle.emptyHint("User messages will appear here"))
            historyList.add(Box.createVerticalGlue())
        } else {
            val conversationId = conversation!!.id
            messages.forEachIndexed { index, message ->
                if (index > 0) {
                    historyList.add(Box.createVerticalStrut(JBUI.scale(PiPanelStyle.CARD_GAP)))
                }
                val card = historyCard(conversationId, index, message)
                historyCards.add(card)
                historyMessages.add(message)
                historyList.add(card)
            }
        }
        historyList.revalidate()
        historyList.repaint()
        SwingUtilities.invokeLater {
            if (disposed || generation != historyLayoutGeneration) return@invokeLater
            validateHistoryLayout()
            if (stickToBottom) scrollToBottom() else anchor?.let { restoreAnchor(it) }
            updateRail()
        }
    }

    /**
     * Lay the history out synchronously: card offsets and the scroll maximum are
     * read right after a rebuild, before the next paint pass would validate.
     */
    private fun validateHistoryLayout() {
        val container = messageRail.parent as? JComponent ?: return
        container.revalidate()
        container.validate()
    }

    private fun pruneExpandedState(messages: List<PiUserMessage>) {
        if (expandedMessages.isEmpty()) return
        val alive = Collections.newSetFromMap(IdentityHashMap<PiUserMessage, Boolean>())
        alive.addAll(messages)
        val iterator = expandedMessages.iterator()
        while (iterator.hasNext()) {
            if (iterator.next() !in alive) iterator.remove()
        }
    }

    private fun isCollapsed(message: PiUserMessage): Boolean =
        message.text.length > COLLAPSE_CHARS && message !in expandedMessages

    private fun toggleExpanded(index: Int, message: PiUserMessage) {
        val conversation = conversations.active() ?: return
        val card = historyCards.getOrNull(index) ?: return
        val anchor = captureBottomAnchor(message, card)
        if (!expandedMessages.remove(message)) expandedMessages.add(message)
        rebuildHistory(conversation, stickToBottom = false, anchor = anchor)
    }

    /** Width available to card body text, minus a safety margin for wrap drift. */
    private fun historyTextWidth(): Int {
        val available = historyScroll.viewport.extentSize.width - JBUI.scale(PiPanelStyle.CARD_TEXT_INSETS) - JBUI.scale(2)
        return available.coerceAtLeast(JBUI.scale(40))
    }

    private fun expandedRows(message: PiUserMessage): Int {
        // Before the first layout the viewport has no width yet; measuring at a
        // tiny width would produce absurd row counts. Rely on the viewport
        // resize hook to measure once the real width is known.
        if (historyScroll.viewport.extentSize.width <= JBUI.scale(80)) return COLLAPSED_ROWS
        val lines = HistoryMetrics.visualLineCount(
            message.text,
            PiSettings.getInstance().conversationFont(),
            historyTextWidth()
        )
        return if (message.text.length > LONG_TEXT_CHARS) lines.coerceAtMost(LONG_TEXT_ROWS) else lines
    }

    private fun scheduleRemeasure() {
        if (remeasurePending) return
        remeasurePending = true
        SwingUtilities.invokeLater {
            remeasurePending = false
            if (!disposed) remeasureHistory()
        }
    }

    /** Re-wrap expanded cards after a font or viewport-width change. */
    private fun remeasureHistory(forceLayout: Boolean = false) {
        if (historyMessages.isEmpty()) return
        val anchor = captureAnchor()
        var changed = false
        historyCards.forEachIndexed { index, card ->
            val message = historyMessages.getOrNull(index) ?: return@forEachIndexed
            val rows = if (isCollapsed(message)) COLLAPSED_ROWS else expandedRows(message)
            if (card.body.rows != rows) {
                card.body.rows = rows
                changed = true
            }
        }
        if (changed || forceLayout) {
            historyList.revalidate()
            val layoutGeneration = historyLayoutGeneration
            val generation = ++remeasureGeneration
            SwingUtilities.invokeLater {
                if (disposed || layoutGeneration != historyLayoutGeneration || generation != remeasureGeneration) return@invokeLater
                validateHistoryLayout()
                restoreAnchor(anchor)
                updateRail()
            }
        } else {
            updateRail()
        }
    }

    private fun updateRail() {
        val viewport = historyScroll.viewport
        val scrollable = viewport.extentSize.height > 0 &&
            historyList.preferredSize.height > viewport.extentSize.height + JBUI.scale(2)
        val visible = historyCards.isNotEmpty() && scrollable
        if (messageRail.isVisible != visible) {
            messageRail.isVisible = visible
            messageRail.parent?.revalidate()
        }
        messageRail.update(historyCards.size, currentTopMessageIndex())
    }

    private fun currentTopMessageIndex(): Int {
        if (historyCards.isEmpty()) return -1
        val viewY = historyScroll.viewport.viewPosition.y
        val index = historyCards.indexOfFirst { it.y + it.height > viewY }
        return if (index < 0) historyCards.lastIndex else index
    }

    private fun jumpToMessage(index: Int) {
        val card = historyCards.getOrNull(index) ?: return
        scrollToY(card.y)
        card.flash()
        updateRail()
    }

    private fun jumpToAdjacentMessage(delta: Int) {
        if (historyCards.isEmpty()) return
        val current = navigationTargetIndex ?: currentTopMessageIndex().coerceAtLeast(0)
        val target = (current + delta).coerceIn(0, historyCards.lastIndex)
        navigationTargetIndex = target
        jumpToMessage(target)
    }

    private fun railTitle(index: Int): String? {
        val message = conversations.active()?.messages?.getOrNull(index) ?: return null
        val head = message.text.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
        val preview = if (head.length > RAIL_TOOLTIP_CHARS) head.take(RAIL_TOOLTIP_CHARS) + "…" else head
        return timeFormat.format(Date(message.timestamp)) + " · " + preview
    }

    private fun installHistoryKeyBindings() {
        fun bind(shortcut: KeyStroke, delta: Int) {
            object : AnAction(), DumbAware {
                override fun actionPerformed(e: AnActionEvent) {
                    jumpToAdjacentMessage(delta)
                }
            }.registerCustomShortcutSet(CustomShortcutSet(shortcut), historyScroll, this)
        }
        bind(KeyStroke.getKeyStroke(KeyEvent.VK_UP, InputEvent.ALT_DOWN_MASK), -1)
        bind(KeyStroke.getKeyStroke(KeyEvent.VK_DOWN, InputEvent.ALT_DOWN_MASK), 1)
    }

    private fun historyCard(conversationId: String, index: Int, message: PiUserMessage): PiHistoryCard {
        val time = PiPanelStyle.secondaryLabel(timeFormat.format(Date(message.timestamp)))
        val body = HistoryTextArea(message.text).apply {
            isEditable = false
            isOpaque = false
            lineWrap = true
            wrapStyleWord = true
            font = PiSettings.getInstance().conversationFont()
            border = PiPanelStyle.cardBodyBorder
        }
        val rewind = PiPanelStyle.iconButton(AllIcons.Actions.Undo, "Rewind conversation to this message") {
            conversations.rewindConversation(conversationId, index)
        }
        val fork = PiPanelStyle.iconButton(AllIcons.Vcs.Branch, "Fork conversation at this message") {
            conversations.forkConversation(conversationId, index)
        }
        val copy = PiPanelStyle.iconButton(AllIcons.Actions.Copy, "Copy") {
            CopyPasteManager.getInstance().setContents(StringSelection(message.text))
        }
        val collapsed = isCollapsed(message)
        body.rows = if (collapsed) COLLAPSED_ROWS else expandedRows(message)
        val expand = if (message.text.length > COLLAPSE_CHARS) expandLink(index, message, collapsed) else null
        return PiHistoryCard(body, time, PiPanelStyle.row(FlowLayout.RIGHT, rewind, fork, copy), expand)
    }

    /** Text-styled toggle: the card body itself stays a selectable text area. */
    private fun expandLink(index: Int, message: PiUserMessage, collapsed: Boolean): JButton {
        val remaining = (message.text.length - COLLAPSE_CHARS).coerceAtLeast(0)
        val longContent = message.text.length > LONG_TEXT_CHARS
        val label = when {
            collapsed && longContent -> "Content too long · Expand ($remaining chars)"
            collapsed -> "Expand ($remaining chars)"
            longContent -> "Content too long · Collapse"
            else -> "Collapse"
        }
        val tip = if (collapsed) "Show the whole message" else "Collapse the message"
        return PiPanelStyle.linkButton(label, tip) { toggleExpanded(index, message) }
    }

    private fun persistDraft() {
        if (syncing) return
        val id = conversations.active()?.id ?: return
        conversations.updateDraft(id, inputArea.text)
    }

    private fun sendDraft() {
        persistDraft()
        conversations.sendDraft()
    }

    private fun copyInputToClipboard() {
        persistDraft()
        CopyPasteManager.getInstance().setContents(StringSelection(inputArea.text))
    }

    private fun installInputContextMenu() {
        val group = DefaultActionGroup().apply {
            add(object : AnAction("Cut", "Cut selected text", AllIcons.Actions.MenuCut), DumbAware {
                override fun actionPerformed(e: AnActionEvent) { inputArea.cut() }
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = inputArea.isEnabled && !inputArea.selectedText.isNullOrEmpty()
                }
                override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
            })
            add(object : AnAction("Copy", "Copy selected text", AllIcons.Actions.Copy), DumbAware {
                override fun actionPerformed(e: AnActionEvent) { inputArea.copy() }
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = inputArea.isEnabled && !inputArea.selectedText.isNullOrEmpty()
                }
                override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
            })
            add(object : AnAction("Paste", "Paste clipboard text", AllIcons.Actions.MenuPaste), DumbAware {
                override fun actionPerformed(e: AnActionEvent) { inputArea.paste() }
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = inputArea.isEnabled
                }
                override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
            })
            addSeparator()
            add(object : AnAction("Insert current file", "Append @path for the active editor file", AllIcons.FileTypes.Text), DumbAware {
                override fun actionPerformed(e: AnActionEvent) {
                    val file = currentEditorFile() ?: return
                    conversations.appendToDraft(PiFileRefs.atFile(project, file))
                }
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = inputArea.isEnabled && currentEditorFile() != null
                }
                override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
            })
            add(object : AnAction("Insert selection", "Append @path#L for the editor selection", AllIcons.Actions.Edit), DumbAware {
                override fun actionPerformed(e: AnActionEvent) {
                    val editor = FileEditorManager.getInstance(project).selectedTextEditor ?: return
                    val file = FileDocumentManager.getInstance().getFile(editor.document) ?: return
                    conversations.appendToDraft(PiFileRefs.atSelection(project, editor, file))
                }
                override fun update(e: AnActionEvent) {
                    val editor = FileEditorManager.getInstance(project).selectedTextEditor
                    e.presentation.isEnabled = inputArea.isEnabled &&
                        editor != null &&
                        FileDocumentManager.getInstance().getFile(editor.document) != null
                }
                override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
            })
            add(object : AnAction("Insert open files", "Append the workspace-open-files block", AllIcons.General.OpenDisk), DumbAware {
                override fun actionPerformed(e: AnActionEvent) { appendOpenWorkspaceFiles() }
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = inputArea.isEnabled
                }
                override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
            })
            addSeparator()
            add(object : AnAction("Send", "Send the draft to Pi", AllIcons.Actions.Execute), DumbAware {
                override fun actionPerformed(e: AnActionEvent) { sendDraft() }
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = inputArea.isEnabled && inputArea.text.isNotBlank()
                }
                override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
            })
            add(object : AnAction("Clear draft", "Clear the input", AllIcons.General.Reset), DumbAware {
                override fun actionPerformed(e: AnActionEvent) {
                    inputArea.text = ""
                    persistDraft()
                }
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = inputArea.isEnabled && inputArea.text.isNotEmpty()
                }
                override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
            })
        }
        PopupHandler.installPopupMenu(inputArea, group, "PiBridge.InputArea")
    }

    private fun installInputFileDrop() {
        val textHandler = inputArea.transferHandler
        inputArea.transferHandler = object : TransferHandler() {
            override fun canImport(support: TransferSupport): Boolean {
                if (!inputArea.isEnabled) return false
                if (droppedFiles(support.transferable).isNotEmpty()) return true
                return textHandler?.canImport(support) == true
            }

            override fun importData(support: TransferSupport): Boolean {
                val files = droppedFiles(support.transferable)
                if (files.isNotEmpty()) {
                    val refs = PiFileRefs.atFiles(project, files)
                    if (refs.isNotBlank()) {
                        conversations.appendToDraft(refs, block = true)
                        return true
                    }
                }
                return textHandler?.importData(support) == true
            }

            override fun canImport(comp: JComponent, flavors: Array<DataFlavor>): Boolean {
                if (!inputArea.isEnabled) return false
                if (FileCopyPasteUtil.isFileListFlavorAvailable(flavors)) return true
                return textHandler?.canImport(comp, flavors) == true
            }

            override fun importData(comp: JComponent, t: Transferable): Boolean {
                val files = droppedFiles(t)
                if (files.isNotEmpty()) {
                    val refs = PiFileRefs.atFiles(project, files)
                    if (refs.isNotBlank()) {
                        conversations.appendToDraft(refs, block = true)
                        return true
                    }
                }
                return textHandler?.importData(comp, t) == true
            }

            override fun getSourceActions(c: JComponent): Int =
                textHandler?.getSourceActions(c) ?: COPY

            override fun exportToClipboard(comp: JComponent, clip: Clipboard, action: Int) {
                textHandler?.exportToClipboard(comp, clip, action)
            }
        }
    }

    private fun droppedFiles(transferable: Transferable): List<VirtualFile> {
        val local = LocalFileSystem.getInstance()
        val fromList = try {
            val ioFiles = FileCopyPasteUtil.getFileList(transferable) ?: emptyList()
            ioFiles.mapNotNull { io ->
                local.refreshAndFindFileByIoFile(io) ?: local.findFileByIoFile(io)
            }
        } catch (_: Exception) {
            emptyList()
        }
        if (fromList.isNotEmpty()) return fromList

        val found = mutableListOf<VirtualFile>()
        for (flavor in transferable.transferDataFlavors) {
            val data = try {
                transferable.getTransferData(flavor)
            } catch (_: Exception) {
                continue
            }
            when (data) {
                is VirtualFile -> found.add(data)
                is Array<*> -> found.addAll(data.filterIsInstance<VirtualFile>())
                is Collection<*> -> found.addAll(data.filterIsInstance<VirtualFile>())
            }
        }
        return found
    }

    private fun currentEditorFile(): VirtualFile? {
        FileEditorManager.getInstance(project).selectedFiles.firstOrNull()?.let { return it }
        val editor = FileEditorManager.getInstance(project).selectedTextEditor ?: return null
        return FileDocumentManager.getInstance().getFile(editor.document)
    }

    private fun appendOpenWorkspaceFiles() {
        persistDraft()
        val projectPath = project.basePath ?: ""
        val paths = FileEditorManager.getInstance(project).openFiles
            .filter { it.isValid && !it.isDirectory }
            .map { file ->
                if (file.path.startsWith(projectPath)) {
                    file.path.removePrefix(projectPath).removePrefix("/")
                } else {
                    file.path
                }
            }
            .distinct()
        if (paths.isEmpty()) {
            Messages.showInfoMessage(project, "No open workspace files.", "Pi Bridge")
            return
        }
        conversations.appendWorkspaceFiles(paths)
    }

    private fun installComboDeleteClickHandler() {
        val popup = combo.ui.getAccessibleChild(combo, 0) as? ComboPopup ?: return
        val list = popup.list
        if (list.getClientProperty("pi-combo-delete") == true) return
        list.putClientProperty("pi-combo-delete", true)
        list.addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                if (handleComboDeleteClick(list, e)) {
                    e.consume()
                    deletingFromCombo = true
                }
            }

            override fun mouseReleased(e: MouseEvent) {
                if (deletingFromCombo || suppressComboAction) e.consume()
            }

            override fun mouseClicked(e: MouseEvent) {
                if (deletingFromCombo || suppressComboAction) {
                    e.consume()
                    deletingFromCombo = false
                }
            }

            override fun mouseExited(e: MouseEvent) {
                if (comboDeleteHoverIndex != -1) {
                    comboDeleteHoverIndex = -1
                    list.cursor = Cursor.getDefaultCursor()
                    list.repaint()
                }
            }
        })
        list.addMouseMotionListener(object : MouseMotionAdapter() {
            override fun mouseMoved(e: MouseEvent) {
                val hover = deleteHitIndex(list, e)
                list.cursor = if (hover >= 0) Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                else Cursor.getDefaultCursor()
                if (hover != comboDeleteHoverIndex) {
                    comboDeleteHoverIndex = hover
                    list.repaint()
                }
            }
        })
    }

    /**
     * Width the combo popup's overlay scrollbar paints over the right edge of
     * the list cells (in Swing pixels, already HiDPI-scaled).
     *
     * IntelliJ renders the popup's vertical scrollbar on top of the list, so a
     * long conversation list would hide the per-item `×` delete hotspot behind
     * it. Scrollbars that take layout space sit to the right of the cells, so
     * they return 0.
     */
    private fun comboPopupScrollBarInset(list: JList<*>): Int {
        val scroll = SwingUtilities.getAncestorOfClass(JScrollPane::class.java, list) as? JScrollPane ?: return 0
        val bar = scroll.verticalScrollBar ?: return 0
        if (!bar.isVisible) return 0
        val barWidth = bar.width.takeIf { it > 0 } ?: bar.preferredSize.width
        if (barWidth <= 0) return 0
        val barParent = bar.parent
        if (list.width > 0 && barParent != null && bar.width > 0) {
            val barInList = SwingUtilities.convertRectangle(barParent, bar.bounds, list)
            val cellRight = list.width - list.insets.right
            if (barInList.x >= cellRight || barInList.x + barInList.width <= list.width / 2) return 0
            return (cellRight - barInList.x).coerceAtLeast(0)
        }
        val overlapping = (scroll as? JBScrollPane)?.isOverlappingScrollBar == true || !bar.isOpaque
        return if (overlapping) barWidth else 0
    }

    private fun deleteHitIndex(list: JList<*>, e: MouseEvent): Int {
        val index = list.locationToIndex(e.point)
        if (index < 0) return -1
        val conversation = list.model.getElementAt(index) as? PiConversation ?: return -1
        if (conversations.isTerminalAlive(conversation.id)) return -1
        val cell = list.getCellBounds(index, index) ?: return -1
        if (!cell.contains(e.point)) return -1
        val right = cell.x + cell.width - comboPopupScrollBarInset(list)
        if (e.x < right - JBUI.scale(COMBO_DELETE_HIT_PX) || e.x >= right) return -1
        return index
    }

    private fun handleComboDeleteClick(list: JList<*>, e: MouseEvent): Boolean {
        val index = deleteHitIndex(list, e)
        if (index < 0) return false
        val conversation = list.model.getElementAt(index) as? PiConversation ?: return false
        // Block the combo's select-to-activate path so a closed session is
        // not relaunched just to be deleted. Keep the popup open for batch delete.
        suppressComboAction = true
        reopenComboPopup = true
        comboDeleteHoverIndex = -1
        conversations.deleteConversation(conversation.id)
        SwingUtilities.invokeLater { suppressComboAction = false }
        return true
    }

    override fun dispose() {
        disposed = true
        persistDraft()
        conversations.removeListener(listener)
        PiSettings.getInstance().removeChangeListener(settingsListener)
        ToolTipManager.sharedInstance().unregisterComponent(messageRail)
    }

    private inner class ConversationComboRenderer : JPanel(BorderLayout()), javax.swing.ListCellRenderer<PiConversation> {
        private val title = JLabel()
        private val deleteHint = JLabel("×").apply {
            horizontalAlignment = JLabel.RIGHT
            verticalAlignment = JLabel.CENTER
            font = JBUI.Fonts.smallFont()
            isOpaque = false
        }
        private val content = JPanel(BorderLayout(JBUI.scale(4), 0)).apply {
            isOpaque = false
            add(title, BorderLayout.CENTER)
            add(deleteHint, BorderLayout.EAST)
        }
        private var lastScrollBarInset = -1

        init {
            isOpaque = true
            border = JBUI.Borders.empty(2, 6)
            add(content, BorderLayout.CENTER)
        }

        override fun getListCellRendererComponent(
            list: JList<out PiConversation>,
            value: PiConversation?,
            index: Int,
            isSelected: Boolean,
            cellHasFocus: Boolean
        ): Component {
            val conversation = value
            val alive = conversation != null && conversations.isTerminalAlive(conversation.id)
            val working = conversation != null && conversations.isAgentWorking(conversation.id)
            val suffix = when {
                conversation == null -> ""
                working -> " ●"
                !alive -> " (closed)"
                else -> ""
            }
            title.text = (conversation?.title ?: "No conversations") + suffix
            val showDelete = index >= 0 && conversation != null && !alive
            val overDelete = showDelete && index == comboDeleteHoverIndex
            deleteHint.isVisible = showDelete
            if (showDelete) {
                deleteHint.isOpaque = overDelete
                deleteHint.background = if (overDelete) {
                    JBUI.CurrentTheme.ActionButton.hoverBackground()
                } else {
                    null
                }
                deleteHint.foreground = JBUI.CurrentTheme.ContextHelp.FOREGROUND
            }
            val selectedBg = list.selectionBackground
            val selectedFg = list.selectionForeground
            val normalBg = list.background
            val normalFg = if (conversation != null && !alive && !working) JBColor.GRAY else list.foreground
            background = if (isSelected) selectedBg else normalBg
            title.foreground = if (isSelected) selectedFg else normalFg
            if (index < 0) {
                border = JBUI.Borders.empty(2, 6)
            }
            // DarculaComboBoxUI / ComboBoxPopup wrap the renderer and overwrite the
            // outer component's border with COMBO_ITEM_BORDER on every cell paint,
            // so reserve the overlay-scrollbar inset on the inner content panel.
            val scrollBarInset = if (index >= 0) comboPopupScrollBarInset(list) else 0
            if (scrollBarInset != lastScrollBarInset) {
                lastScrollBarInset = scrollBarInset
                content.border = BorderFactory.createEmptyBorder(0, 0, 0, scrollBarInset)
            }
            return this
        }
    }

    private inner class RecoverOperationAction : AnAction(
        "Sync current session", "Adopt the confirmed Pi state without repeating the operation", AllIcons.Actions.Refresh
    ), DumbAware {
        override fun actionPerformed(e: AnActionEvent) {
            persistDraft()
            conversations.active()?.let { conversations.reconcileOperation(it.id) }
        }

        override fun update(e: AnActionEvent) {
            val action = conversations.active()?.let { conversations.operationRecovery(it.id) }
            val preparing = action == PiConversationService.OperationRecovery.STOP_PREPARATION
            e.presentation.isEnabledAndVisible = action != null
            e.presentation.text = if (preparing) "Stop fork preparation" else "Sync current session"
            e.presentation.description = if (preparing) "Stop preparing the fork and keep the copy" else
                "Adopt the confirmed Pi state without repeating the operation"
            e.presentation.icon = if (preparing) AllIcons.General.Remove else AllIcons.Actions.Refresh
        }

        override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
    }

    private inner class RestoreTextAction : AnAction(
        "Restore text", "Append the saved rewind text to your draft", AllIcons.Actions.Undo
    ), DumbAware {
        override fun actionPerformed(e: AnActionEvent) {
            persistDraft()
            conversations.active()?.let { conversations.restoreRecoveryText(it.id) }
        }

        override fun update(e: AnActionEvent) {
            e.presentation.isEnabledAndVisible = !conversations.active()?.recoveryText.isNullOrEmpty()
        }

        override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
    }

    private inner class NewConversationAction : AnAction("New Conversation", "Start a new Pi conversation", AllIcons.General.Add), DumbAware {
        override fun actionPerformed(e: AnActionEvent) {
            persistDraft()
            conversations.createConversation()
        }

        override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
    }

    private inner class RenameConversationAction : AnAction("Rename Conversation", "Rename the active conversation", AllIcons.Actions.Edit), DumbAware {
        override fun actionPerformed(e: AnActionEvent) {
            val active = conversations.active() ?: return
            val newTitle = Messages.showInputDialog(
                project,
                "Conversation name",
                "Rename Conversation",
                Messages.getQuestionIcon(),
                active.title,
                null
            )?.trim() ?: return
            if (newTitle.isEmpty()) return
            // Uniqueness enforced by the service; it warns on duplicates.
            conversations.rename(active.id, newTitle)
        }

        override fun update(e: AnActionEvent) {
            e.presentation.isEnabled = conversations.active() != null
        }

        override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
    }

    private inner class DeleteConversationAction : AnAction("Delete Conversation", "Close the terminal and delete this conversation", AllIcons.General.Remove), DumbAware {
        override fun actionPerformed(e: AnActionEvent) {
            val id = conversations.active()?.id ?: return
            conversations.deleteConversation(id)
        }

        override fun update(e: AnActionEvent) {
            e.presentation.isEnabled = conversations.active() != null
        }

        override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
    }

    private inner class CheckTerminalAction : AnAction(
        "Restore Terminal",
        "Reopen a closed Pi terminal and resume its session",
        AllIcons.Actions.Refresh
    ), DumbAware {
        override fun actionPerformed(e: AnActionEvent) {
            val id = conversations.active()?.id ?: return
            conversations.checkTerminal(id)
        }

        override fun update(e: AnActionEvent) {
            e.presentation.isEnabled = conversations.active() != null
        }

        override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
    }

    private inner class FocusTerminalAction : AnAction("Focus Terminal", "Focus the terminal bound to this conversation", AllIcons.General.Locate), DumbAware {
        override fun actionPerformed(e: AnActionEvent) {
            val id = conversations.active()?.id ?: return
            conversations.focusTerminal(id)
        }

        override fun update(e: AnActionEvent) {
            e.presentation.isEnabled = conversations.active() != null
        }

        override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
    }
}
