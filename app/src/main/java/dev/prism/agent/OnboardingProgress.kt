package dev.prism.agent

import android.content.Context
import android.content.SharedPreferences
import dev.prism.agent.session.providerIds

/** Only the page and a known provider ID survive a restart. Credentials never enter the URL. */
internal class OnboardingProgress private constructor(val step: String, private val provider: String? = null) {
    val active get() = step != "done"
    val darkRoom get() = step == "intro" || step == "lighting"
    val savedStep get() = if (step == "lighting") "lit" else step
    val query get() = if (!active) "" else
        "&onboarding=$savedStep" + (provider?.let { "&provider=$it" } ?: "")

    fun darkBars(themeDark: Boolean) = darkRoom || (step != "lit" && themeDark)

    fun save(options: SharedPreferences) {
        options.edit().putString(STEP, savedStep).putString(PROVIDER, provider).apply()
    }

    companion object {
        private const val STEP = "onboarding_step"
        private const val PROVIDER = "onboarding_provider"
        val done = OnboardingProgress("done")

        fun parse(step: String?, provider: String?) = when (step) {
            "intro", "lighting", "lit", "appearance", "permissions" -> OnboardingProgress(step)
            "providers" -> OnboardingProgress(step, provider?.takeIf { it in providerIds })
            "done" -> done
            else -> null
        }

        fun resolve(step: String?, provider: String?, previouslyUsed: () -> Boolean) =
            parse(step, provider) ?: if (previouslyUsed()) done else OnboardingProgress("intro")

        // Run before UpdateSettings or other stores can populate default preferences on launch.
        // Package install dates don't distinguish an upgrade from clearing all app data.
        fun load(context: Context, options: SharedPreferences): OnboardingProgress {
            val step = options.getString(STEP, null)
            val progress = resolve(step, options.getString(PROVIDER, null)) {
                context.getSharedPreferences("prism_updates", Context.MODE_PRIVATE).contains("installed") ||
                    options.all.isNotEmpty() ||
                    listOf("prism_agent_profiles", "prism_task", "provider_accounts").any {
                        context.getSharedPreferences(it, Context.MODE_PRIVATE).all.isNotEmpty()
                    }
            }
            if (step != progress.savedStep) progress.save(options)
            return progress
        }
    }
}
