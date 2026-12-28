package com.v2ray.ang.ui

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class UrlSchemeViewModelTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @AfterEach
    fun tearDown() {
        scope.cancel()
    }

    private fun createViewModel(
        importExecutor: suspend (String) -> Pair<Int, Int> = { 1 to 0 },
        errorLogger: (String, Throwable) -> Unit = { _, _ -> }
    ) = UrlSchemeViewModel(
        ioDispatcher = Dispatchers.Unconfined,
        importScope = scope,
        importExecutor = importExecutor,
        errorLogger = errorLogger
    )

    private val validInput = ExternalImportInput(
        action = "android.intent.action.SEND",
        type = "text/plain",
        text = "https://example.com/sub?token=secret",
        data = null
    )

    @Test
    fun invalidInputGoesToInvalidWithoutImporting() {
        var called = false
        val viewModel = createViewModel(importExecutor = { called = true; 1 to 0 })

        viewModel.submit(ExternalImportInput("android.intent.action.VIEW", null, null, "https://example.com"))

        assertEquals(UrlSchemeUiState.Invalid, viewModel.state.value)
        assertFalse(viewModel.cancel())
        viewModel.confirm()
        assertFalse(called)
    }

    @Test
    fun validInputWaitsForConfirmationAndCancelDoesNotImport() {
        var called = false
        val viewModel = createViewModel(importExecutor = { called = true; 1 to 0 })

        viewModel.submit(validInput)

        assertEquals(UrlSchemeUiState.Confirmation, viewModel.state.value)
        assertTrue(viewModel.cancel())
        assertEquals(UrlSchemeUiState.Idle, viewModel.state.value)
        assertFalse(called)

        viewModel.confirm()
        assertFalse(called)
    }

    @Test
    fun confirmImportsOnlyAfterExplicitConfirmationAndReportsSuccess() {
        var receivedUrl: String? = null
        val gate = CompletableDeferred<Pair<Int, Int>>()
        val viewModel = createViewModel(importExecutor = { url ->
            receivedUrl = url
            gate.await()
        })

        viewModel.submit(validInput)
        viewModel.confirm()

        assertEquals(UrlSchemeUiState.Importing, viewModel.state.value)
        assertFalse(viewModel.cancel())
        assertEquals("https://example.com/sub?token=secret", receivedUrl)
        // A second confirm is ignored while importing.
        viewModel.confirm()

        gate.complete(0 to 1)
        assertEquals(UrlSchemeUiState.Result(true), viewModel.state.value)
    }

    @Test
    fun importWithoutChangesReportsFailure() {
        val viewModel = createViewModel(importExecutor = { 0 to 0 })

        viewModel.submit(validInput)
        viewModel.confirm()

        assertEquals(UrlSchemeUiState.Result(false), viewModel.state.value)
    }

    @Test
    fun importExceptionIsLoggedAndReportsFailureWithoutShowingUrl() {
        val errors = mutableListOf<String>()
        val viewModel = createViewModel(
            importExecutor = { throw IllegalStateException("boom") },
            errorLogger = { message, _ -> errors.add(message) }
        )

        viewModel.submit(validInput)
        viewModel.confirm()

        assertEquals(UrlSchemeUiState.Result(false), viewModel.state.value)
        assertEquals(listOf("External configuration import failed"), errors)
    }

    @Test
    fun submitIsIgnoredUntilStateReturnsToIdle() {
        val viewModel = createViewModel()

        viewModel.submit(validInput)
        assertEquals(UrlSchemeUiState.Confirmation, viewModel.state.value)
        // Still confirming: a second submit must not replace the pending URL.
        viewModel.submit(
            ExternalImportInput("android.intent.action.SEND", "text/plain", "https://other.example/", null)
        )
        assertEquals(UrlSchemeUiState.Confirmation, viewModel.state.value)
        assertTrue(viewModel.cancel())
        assertEquals(UrlSchemeUiState.Idle, viewModel.state.value)
    }
}
