package com.github.jvsena42.mandacaru.data.update

import com.github.jvsena42.mandacaru.domain.update.VersionComparator
import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NewestReleaseTest {

    @Test
    fun `a newer beta is found in GitHub's list and is newer than the beta before it`() {
        val body = """[{"tag_name":"v0.1.1-beta","prerelease":true,"html_url":"https://example.org",""" +
            """"assets":[{"name":"btc-offgrid-0.1.1-beta.apk","browser_download_url":"https://example.org/a.apk"}]}]"""
        val newest = newestRelease(Gson(), body)

        assertEquals("v0.1.1-beta", newest.tagName)
        assertEquals("https://example.org/a.apk", newest.assets.single().browserDownloadUrl)
        assertTrue(VersionComparator.isNewer("0.1.1-beta", "0.1.0-beta"))
    }

    @Test
    fun `no release at all is a failed check, not an update`() {
        assertTrue(runCatching { newestRelease(Gson(), "[]") }.isFailure)
    }
}
