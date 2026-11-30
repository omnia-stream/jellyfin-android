/*
 * Omnia additions.
 * Copyright (C) 2026 Omnia Stream, LLC
 * GPL-2.0-or-later. See the licence file at the root of this repository.
 */
package com.omniastream.auth

import com.omniastream.api.OmniaApi
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.jellyfin.sdk.Jellyfin

/**
 * Opening the sign-in screen while still signed in to Omnia (say with no server yet, after a restart) carries on with
 * that sign-in instead of showing "Sign in" again, and never shows a new code by itself.
 */
class OmniaSignInResumeTest : FunSpec({
    fun signIn(tokens: TokenStore, api: OmniaApi) =
        OmniaSignIn(mockk<Jellyfin>(relaxed = true), tokens, api, "Test phone", dispatcher = Dispatchers.Default)

    suspend fun OmniaSignIn.settle(): OmniaSignIn.State = withTimeout(5_000) {
        var s = state.value
        while (s == OmniaSignIn.State.Starting || s == OmniaSignIn.State.Idle) {
            delay(10)
            s = state.value
        }
        s
    }

    test("signed in with no server: shows the no-server screen (Vault and sign-out) instead of Sign in") {
        val tokens = mockk<TokenStore> { every { token() } returns "device-token" }
        val api = mockk<OmniaApi> { coEvery { me() } returns OmniaApi.Me("m-test", "t@example.invalid", null, true) }
        val s = signIn(tokens, api)
        s.resume()
        s.settle() shouldBe OmniaSignIn.State.NoServer
        coVerify(exactly = 0) { api.startPairing(any()) }
    }

    test("not signed in: stays at the start and asks Omnia nothing") {
        val tokens = mockk<TokenStore> { every { token() } returns null }
        val api = mockk<OmniaApi>()
        val s = signIn(tokens, api)
        s.resume()
        delay(300)
        s.state.value shouldBe OmniaSignIn.State.Idle
        coVerify(exactly = 0) { api.me() }
        coVerify(exactly = 0) { api.startPairing(any()) }
    }

    test("token revoked on the website: forgets it and waits for Sign in (no code shown by itself)") {
        val tokens = mockk<TokenStore>(relaxUnitFun = true) { every { token() } returns "revoked" }
        val api = mockk<OmniaApi> { coEvery { me() } throws OmniaApi.HttpException(401, null) }
        val s = signIn(tokens, api)
        s.resume()
        withTimeout(5_000) { while (runCatching { verify { tokens.clear() } }.isFailure) delay(10) }
        delay(100)
        s.state.value shouldBe OmniaSignIn.State.Idle
        coVerify(exactly = 0) { api.startPairing(any()) }
    }

    test("a paused account shows the paused screen") {
        val tokens = mockk<TokenStore> { every { token() } returns "device-token" }
        val api = mockk<OmniaApi> { coEvery { me() } throws OmniaApi.HttpException(402, "paused") }
        val s = signIn(tokens, api)
        s.resume()
        s.settle() shouldBe OmniaSignIn.State.Failed(OmniaSignIn.Reason.PAUSED)
    }

    test("does nothing when a sign-in is already showing something") {
        val tokens = mockk<TokenStore> { every { token() } returns "device-token" }
        val api = mockk<OmniaApi> { coEvery { me() } returns OmniaApi.Me("m-test", "t@example.invalid", null, true) }
        val s = signIn(tokens, api)
        s.resume()
        s.settle() shouldBe OmniaSignIn.State.NoServer
        s.resume() // e.g. the screen shown again
        delay(100)
        coVerify(exactly = 1) { api.me() }
    }
})
