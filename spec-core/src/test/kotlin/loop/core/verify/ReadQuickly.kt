package loop.core.verify

import loop.core.workflow.TestLanguage
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

/** Every pattern of [language] reads all the [inputs], long or hostile, with no stack overflow and within 5 seconds. */
internal fun assertReadsQuickly(
    language: TestLanguage,
    inputs: List<String>,
) {
    val took =
        measureTime {
            listOfNotNull(language.test, language.skip, language.assertion, language.stringsAndComments).forEach { pattern ->
                val regex = Regex(pattern, RegexOption.MULTILINE)
                inputs.forEach { input -> regex.findAll(input).count() }
            }
        }
    assertTrue(took < 5.seconds, "${language.name} took $took")
}
