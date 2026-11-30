/*
 * Omnia additions.
 * Copyright (C) 2026 Omnia Stream, LLC
 * GPL-2.0-or-later. See the licence file at the root of this repository.
 */
package com.omniastream.vault

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** Checks on files that hold privacy rules (security review 9: M2 backups, P1 saved screen state). */
class VaultPrivacyRulesTest : FunSpec({
    // Unit tests run from the app module's folder.
    val res = File("src/main/res/xml")
    val domains = listOf("root", "file", "database", "sharedpref", "external")

    fun parse(name: String) = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File(res, name)).documentElement

    fun Element.children(tag: String): List<Element> {
        val nodes = getElementsByTagName(tag)
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }

    fun checkNothingCopied(section: Element) {
        section.children("include") shouldBe emptyList() // an include would copy it (and its sign-in)
        // An empty list would mean "everything", so each domain must be excluded explicitly.
        section.children("exclude").filter { it.getAttribute("path") == "." }.map { it.getAttribute("domain") } shouldContainAll domains
    }

    test("M2: Android backups (up to Android 11) copy nothing, so no sign-in to the member's server") {
        checkNothingCopied(parse("backup_content.xml"))
    }

    test("M2: Android 12+ cloud backup and phone-to-phone transfer copy nothing") {
        val rules = parse("data_extraction_rules.xml")
        rules.children("cloud-backup").size shouldBe 1
        rules.children("device-transfer").size shouldBe 1
        checkNothingCopied(rules.children("cloud-backup").single())
        checkNothingCopied(rules.children("device-transfer").single())
    }

    test("M2: backup is off in the manifest and both rule files are wired up") {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        manifest shouldContain """android:allowBackup="false""""
        manifest shouldContain """android:fullBackupContent="@xml/backup_content""""
        manifest shouldContain """android:dataExtractionRules="@xml/data_extraction_rules""""
    }

    test("the Vault blocks screenshots except in a debug build made for store screenshots") {
        val gradle = File("build.gradle.kts").readText()
        val release = gradle.substringAfter("getByName(\"release\")").substringBefore("getByName(\"debug\")")
        release shouldContain """buildConfigField("boolean", "OMNIA_STORE_SCREENSHOTS", "false")"""
        val activity = File("src/main/java/com/omniastream/vault/VaultActivity.kt").readText()
        activity shouldContain "if (!(BuildConfig.DEBUG && BuildConfig.OMNIA_STORE_SCREENSHOTS))"
        // Off by default, also in the debug build these tests run against.
        org.jellyfin.mobile.BuildConfig.OMNIA_STORE_SCREENSHOTS shouldBe false
    }

    test("P1: the passphrase or recovery code is never kept in saved screen state") {
        val screen = File("src/main/java/com/omniastream/vault/VaultScreen.kt").readText()
        screen shouldContain "var secret by remember {"
        screen shouldNotContain "secret by rememberSaveable"
    }
})
