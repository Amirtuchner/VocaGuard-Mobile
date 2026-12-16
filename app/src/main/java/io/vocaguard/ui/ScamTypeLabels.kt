package io.vocaguard.ui

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import io.vocaguard.R
import io.vocaguard.data.ScamType

/** Display name of a scam type, in the app's language (shared by History and Settings). */
@StringRes
fun ScamType.labelRes(): Int = when (this) {
    ScamType.UNKNOWN -> R.string.scam_unknown
    ScamType.IRS_SCAM -> R.string.scam_irs
    ScamType.TECH_SUPPORT -> R.string.scam_tech
    ScamType.BANK_FRAUD -> R.string.scam_bank
    ScamType.LOTTERY_PRIZE -> R.string.scam_lottery
    ScamType.SOCIAL_SECURITY -> R.string.scam_social_security
    ScamType.ROBOCALL -> R.string.scam_robocall
    ScamType.PHISHING -> R.string.scam_phishing
    ScamType.INSURANCE -> R.string.scam_insurance
    ScamType.INVESTMENT_SCAM -> R.string.scam_investment
    ScamType.DONATION_FRAUD -> R.string.scam_donation
    ScamType.ROMANCE_SCAM -> R.string.scam_romance
    ScamType.DELIVERY_SCAM -> R.string.scam_delivery
    ScamType.JOB_SCAM -> R.string.scam_job
    ScamType.SOCIAL_ENGINEERING -> R.string.scam_social_eng
    ScamType.FAMILY_EMERGENCY -> R.string.scam_family
    ScamType.RECOVERY_SCAM -> R.string.scam_recovery
}

/** Label for a scam type stored by name (transcripts keep the enum name). */
@Composable
fun scamTypeLabel(name: String): String {
    val type = ScamType.entries.firstOrNull { it.name == name }
    return if (type != null) stringResource(type.labelRes())
    else name.replace("_", " ").lowercase().replaceFirstChar { it.uppercase() }
}
