package com.matflixtv.app.ui

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.matflixtv.app.R
import com.matflixtv.app.data.source.MatflixConfig
import com.matflixtv.app.data.source.StremioAccountMeta
import com.matflixtv.app.data.source.StremioAddon
import com.matflixtv.app.data.source.StremioAuthMethod
import com.matflixtv.app.data.source.StremioAutoAssociation
import com.matflixtv.app.ui.settings.isMatflixPremiumStremioAccount
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class OnboardingStremioConfirmationTest {

    @Test
    fun matflixPremiumConfirmationCopyMatchesExactSpecification() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        assertEquals(
            "Stremio connected",
            ctx.getString(R.string.pl_stremio_auto_connected_title),
        )
        assertEquals(
            "Your Stremio account has been successfully linked to Matflix TV.",
            ctx.getString(R.string.pl_stremio_auto_connected_body_1),
        )
        assertEquals(
            "You can now enjoy additional movies and TV series from your Matflix Premium subscription.",
            ctx.getString(R.string.pl_stremio_auto_connected_body_2_premium),
        )
        assertEquals(
            "You can now enjoy additional movies and TV series from your installed add-ons.",
            ctx.getString(R.string.pl_stremio_auto_connected_body_2),
        )
    }

    @Test
    fun classifiesMatflixPremiumAccountsLocallyWithoutExtraNetworkCalls() {
        // Automatic Matflix onboarding flow.
        assertTrue(
            isMatflixPremiumStremioAccount(
                method = StremioAuthMethod.MATFLIX_AUTO,
                autoAssociation = StremioAutoAssociation(
                    playlistProviderId = 1L,
                    playlistCredentialDigest = "digest",
                    verifiedIdentity = "billy@matflixstreaming.co.uk",
                ),
                verifiedIdentity = "billy@matflixstreaming.co.uk",
                addons = emptyList(),
            ),
        )

        // Manual email/password sign-in using a Matflix Premium Stremio address.
        assertTrue(
            isMatflixPremiumStremioAccount(
                method = StremioAuthMethod.EMAIL_PASSWORD,
                autoAssociation = null,
                verifiedIdentity = "BILLY@MATFLIXSTREAMING.CO.UK",
                addons = emptyList(),
            ),
        )

        // QR-linked account carrying Matflix Premium add-on.
        val matflixAddon = StremioAddon(
            base = "https://premium.matflixstreaming.co.uk",
            id = "uk.co.matflix.premium",
            name = "Matflix Premium",
            catalogs = emptyList(),
            resources = emptyList(),
        )
        assertTrue(
            isMatflixPremiumStremioAccount(
                method = StremioAuthMethod.QR_CODE,
                autoAssociation = null,
                verifiedIdentity = "custom@example.com",
                addons = listOf(matflixAddon),
            ),
        )

        // Existing auto-linked metadata on reconnect.
        assertTrue(
            isMatflixPremiumStremioAccount(
                method = StremioAuthMethod.QR_CODE,
                autoAssociation = null,
                verifiedIdentity = null,
                addons = emptyList(),
                existingMeta = StremioAccountMeta(providerId = 2L, autoLinked = true),
            ),
        )

        // Independent personal Stremio account retains generic add-ons wording.
        val cinemeta = StremioAddon(
            base = "https://v3-cinemeta.strem.io",
            id = "com.linvo.cinemeta",
            name = "Cinemeta",
            catalogs = emptyList(),
            resources = emptyList(),
        )
        assertFalse(
            isMatflixPremiumStremioAccount(
                method = StremioAuthMethod.QR_CODE,
                autoAssociation = null,
                verifiedIdentity = "alex@gmail.com",
                addons = listOf(cinemeta),
                existingMeta = StremioAccountMeta(providerId = 3L, email = "alex@gmail.com", autoLinked = false),
            ),
        )
        assertFalse(MatflixConfig.isMatflixStremioEmail("alex@gmail.com"))
        assertTrue(MatflixConfig.isMatflixStremioEmail("  billy@matflixstreaming.co.uk  "))
    }
}
