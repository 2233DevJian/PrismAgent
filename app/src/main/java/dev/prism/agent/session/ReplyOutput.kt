package dev.prism.agent.session

/** A delta extends the current assistant message; a new message opens its own bubble. */
fun interface ReplyOutput {
    operator fun invoke(text: String)
    fun newMessage(text: String) = invoke("\n\n" + text)
}
