package app.wacr.core

class MemoryJournalStore : JournalStore {
    private var text: String = ""
    override fun load() = text
    override fun save(text: String) {
        this.text = text
    }
}
