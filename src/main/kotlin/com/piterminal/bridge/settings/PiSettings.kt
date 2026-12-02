package com.piterminal.bridge.settings

import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.colors.EditorColorsManager
import java.awt.Font
import java.util.concurrent.CopyOnWriteArrayList
import javax.swing.text.StyleContext

/**
 * Persistent settings for Pi Terminal Bridge.
 * Storage name was reset so older XML (boolean defaults that could not persist
 * unchecked options) is ignored.
 */
@Service(Service.Level.APP)
@State(
    name = "PiTerminalBridgeSettings",
    storages = [Storage("PiTerminalBridgeSettings.xml")]
)
class PiSettings : PersistentStateComponent<PiSettings.State> {

    class State {
        var piCommand: String = "pi"
        var model: String = "Default"
        var customModelId: String = ""
        var thinkingLevel: String = "Default"
        var extraArgs: String = ""
        var shellPath: String = ""
        var conversationFontSize: Int = DEFAULT_FONT_SIZE
        /** Empty keeps [conversationFont]. Otherwise a physical family for the prompt only. */
        var inputFontFamily: String = ""
        // Align with Java/XML boolean default (false) so unchecked values persist.
        var sendWithCtrlEnter: Boolean = false
        var soundOnAgentEnd: Boolean = false
        var attentionOnAgentEnd: Boolean = false
        /**
         * 0 is the 0.4.1 default (attention off). The first load turns attention on and stores 1,
         * so a later uncheck still persists: the boolean itself stays default-false for XML.
         */
        var attentionOnAgentEndDefaultRevision: Int = 0
        var openModifiedFiles: Boolean = false
    }

    private var myState = State()
    private val listeners = CopyOnWriteArrayList<ChangeListener>()

    fun interface ChangeListener {
        fun settingsChanged()
    }

    override fun getState(): State = myState

    override fun loadState(state: State) {
        myState = state
        applyAttentionDefault()
    }

    override fun noStateLoaded() {
        myState.sendWithCtrlEnter = true
        myState.conversationFontSize = DEFAULT_FONT_SIZE
        applyAttentionDefault()
    }

    private fun applyAttentionDefault() {
        if (myState.attentionOnAgentEndDefaultRevision >= 1) return
        myState.attentionOnAgentEnd = true
        myState.attentionOnAgentEndDefaultRevision = 1
    }

    fun addChangeListener(listener: ChangeListener) {
        listeners.add(listener)
    }

    fun removeChangeListener(listener: ChangeListener) {
        listeners.remove(listener)
    }

    fun notifyChanged() {
        listeners.forEach { it.settingsChanged() }
    }

    fun conversationFont(): Font {
        val size = myState.conversationFontSize.coerceIn(MIN_FONT_SIZE, MAX_FONT_SIZE)
        val family = EditorColorsManager.getInstance().globalScheme.editorFontName
        // Match Editor > Font family; StyleContext adds CJK fallback the editor uses.
        return StyleContext.getDefaultStyleContext().getFont(family, Font.PLAIN, size)
    }

    /** Prompt face. History stays on [conversationFont]. */
    fun inputFont(): Font = PiInputFonts.resolve(myState.inputFontFamily, conversationFont())

    companion object {
        const val DEFAULT_FONT_SIZE = 14
        const val MIN_FONT_SIZE = 8
        const val MAX_FONT_SIZE = 32

        fun getInstance(): PiSettings = service()
    }
}
