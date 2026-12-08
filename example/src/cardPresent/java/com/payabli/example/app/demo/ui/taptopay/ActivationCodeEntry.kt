package com.payabli.example.app.demo.ui.taptopay

/**
 * The activation code as typed or pasted: at most six ASCII digits, leading zeros kept.
 *
 * @property digits the digits kept, in order.
 */
@ConsistentCopyVisibility
data class ActivationCodeEntry private constructor(
    val digits: String,
) {
    /** Whether the code can be sent. */
    val isComplete: Boolean get() = digits.length == LENGTH

    /**
     * The digit one box shows.
     *
     * @param index the box, from 0.
     * @return the digit, or null when nothing has been typed there yet.
     */
    fun digitAt(index: Int): Char? = digits.getOrNull(index)

    /** How many digits are held, never which. */
    override fun toString(): String = "ActivationCodeEntry(${digits.length} of $LENGTH digits)"

    companion object {
        /** How many digits an activation code has. */
        const val LENGTH: Int = 6

        /**
         * Keeps the first six ASCII digits of [text] and drops everything else.
         *
         * @param text what the field holds, typed or pasted.
         * @return the entry.
         */
        fun of(text: String): ActivationCodeEntry = ActivationCodeEntry(text.filter { it in '0'..'9' }.take(LENGTH))

        /**
         * Takes a code from elsewhere, such as the token server, only as it stands.
         *
         * @param code the code as received.
         * @return the entry, or null when [code] is not six ASCII digits and nothing else.
         */
        fun exactly(code: String): ActivationCodeEntry? = if (isCode(code)) of(code) else null

        /**
         * Whether [text] is an activation code as it stands: six ASCII digits and nothing else.
         *
         * @param text a code from elsewhere, such as the token server.
         * @return true when keeping only its digits changes nothing and leaves six.
         */
        fun isCode(text: String): Boolean {
            val entry = of(text)
            return entry.isComplete && entry.digits == text
        }
    }
}
