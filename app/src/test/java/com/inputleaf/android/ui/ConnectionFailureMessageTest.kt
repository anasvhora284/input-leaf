package com.inputleaf.android.ui

import com.google.common.truth.Truth.assertThat
import com.inputleaf.android.network.ClientCertificateSummary
import com.inputleaf.android.network.ClientCertificateValidationResult
import com.inputleaf.android.network.ConnectResult
import org.junit.Test

class ConnectionFailureMessageTest {
    @Test fun `policy mismatch explains how to recover`() {
        assertThat(
            connectionFailureMessage(
                ConnectResult.FailureReason.TLS_AGAINST_PLAIN_SERVER
            )
        ).contains("remove it from Trusted servers and use Auto")
    }

    @Test fun `each connection failure has a user-facing message`() {
        for (reason in ConnectResult.FailureReason.entries) {
            assertThat(connectionFailureMessage(reason)).isNotEmpty()
        }
    }

    @Test fun `incompatible server details are preserved`() {
        assertThat(
            connectionFailureMessage(
                ConnectResult.FailureReason.INCOMPATIBLE,
                "Server requires 2.0",
            )
        ).isEqualTo("Server requires 2.0")
    }

    @Test fun `client certificate required asks the user to trust the phone in Deskflow`() {
        assertThat(
            connectionFailureMessage(ConnectResult.FailureReason.CLIENT_CERT_REQUIRED)
        ).contains("fingerprint")
    }

    @Test fun `client certificate import failures are actionable`() {
        val failures = listOf(
            ClientCertificateValidationResult.IncorrectPassword,
            ClientCertificateValidationResult.InvalidFormat,
            ClientCertificateValidationResult.NoPrivateKey,
            ClientCertificateValidationResult.KeyMismatch,
            ClientCertificateValidationResult.Expired,
            ClientCertificateValidationResult.NotYetValid,
            ClientCertificateValidationResult.UnsupportedKey,
            ClientCertificateValidationResult.StorageError,
        )
        for (failure in failures) {
            assertThat(clientCertificateImportError(failure)).isNotEmpty()
        }
        assertThat(
            clientCertificateImportError(
                ClientCertificateValidationResult.Success(
                    ClientCertificateSummary("", "", 0, "")
                )
            )
        ).isNull()
    }
}
