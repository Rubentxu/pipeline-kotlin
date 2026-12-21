package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.domain.option.OptionAnswer
import dev.rubentxu.pipeline.v2.domain.option.OptionDependencyValue
import dev.rubentxu.pipeline.v2.domain.option.OptionProvider
import dev.rubentxu.pipeline.v2.domain.option.OptionRefusal
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.atomic.AtomicInteger

/**
 * The controlled provider the startup rows ask, discovered like a deployment-installed
 * provider: by the service file this lane carries, through the same composition the real
 * startup asks.
 *
 * ## What it answers, by mode
 *
 * The mode is a fact of the PROCESS the row measures, so it travels the way a deployment
 * fact travels: a system property (`pkh849.controlled.mode`) in a child JVM, the companion
 * in this process. `offer` answers `main` and `develop`; `withdrawn` answers only
 * `develop`, so `main` is a selection the catalog no longer stands behind; `fail` refuses
 * the way a provider whose host is down refuses.
 *
 * It counts the questions it was asked, so a row can tell a provider that was never asked
 * from one that answered.
 */
class ControlledOptionProvider : OptionProvider {

    override val providerId: String = PROVIDER_ID

    override fun options(
        parameter: String,
        dependencies: List<OptionDependencyValue>,
    ): OptionAnswer {
        questions.incrementAndGet()
        countQuestion()
        return when (mode()) {
            MODE_WITHDRAWN -> OptionAnswer.Offered(listOf("develop"))
            MODE_FAIL -> OptionAnswer.Refused(
                OptionRefusal.TheProviderRefused(
                    parameter,
                    PROVIDER_ID,
                    "the controlled provider is down",
                ),
            )

            else -> OptionAnswer.Offered(listOf("main", "develop"))
        }
    }

    /**
     * Appends one line to the count file a child row named, so a parent process can
     * count the questions a child JVM asked without sharing its memory.
     */
    private fun countQuestion() {
        val named = System.getProperty(COUNT_FILE_PROPERTY) ?: return
        Files.writeString(
            Path.of(named), "question\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND,
        )
    }

    companion object {

        /** The id the scripts of the startup rows name. */
        const val PROVIDER_ID: String = "pkh849-controlled"

        /** The mode that offers every text. */
        const val MODE_OFFER: String = "offer"

        /** The mode whose catalog no longer offers `main`. */
        const val MODE_WITHDRAWN: String = "withdrawn"

        /** The mode that refuses every question. */
        const val MODE_FAIL: String = "fail"

        /** The system property a child JVM reads its mode from. */
        const val MODE_PROPERTY: String = "pkh849.controlled.mode"

        /** The system property a child JVM reads the file it counts its questions in. */
        const val COUNT_FILE_PROPERTY: String = "pkh849.controlled.countFile"

        /** The mode of this process when it is set from the lane instead of the property. */
        @Volatile
        var modeOverride: String? = null

        /** How many questions this process has been asked. */
        val questions: AtomicInteger = AtomicInteger(0)

        /** The mode in effect: the property of this process first, then the lane's override. */
        fun mode(): String =
            System.getProperty(MODE_PROPERTY) ?: modeOverride ?: MODE_OFFER

        /** Restarts the count and clears the override, for the next row. */
        fun reset() {
            modeOverride = null
            questions.set(0)
        }
    }
}
