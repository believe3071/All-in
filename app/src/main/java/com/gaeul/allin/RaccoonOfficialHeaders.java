package com.gaeul.allin;

import java.net.HttpURLConnection;

/** Official Raccoon desktop 1.3.0 chat fingerprint (box-agent 1.0.7, openai-python 2.8.0). */
final class RaccoonOfficialHeaders {
    private RaccoonOfficialHeaders() {}
    static void apply(HttpURLConnection c) {
        c.setRequestProperty("Accept", "application/json");
        c.setRequestProperty("User-Agent", "AsyncOpenAI/Python 2.8.0");
        c.setRequestProperty("X-Stainless-Lang", "python");
        c.setRequestProperty("X-Stainless-Package-Version", "2.8.0");
        c.setRequestProperty("X-Stainless-OS", "MacOS");
        c.setRequestProperty("X-Stainless-Arch", "arm64");
        c.setRequestProperty("X-Stainless-Runtime", "CPython");
        c.setRequestProperty("X-Stainless-Runtime-Version", "3.12.13");
        c.setRequestProperty("X-Stainless-Async", "async:asyncio");
        c.setRequestProperty("x-stainless-retry-count", "0");
        c.setRequestProperty("x-stainless-read-timeout", "1200.0");
        c.setRequestProperty("x-client-name", "@raccoon/office-desktop");
        c.setRequestProperty("x-client-platform", "desktop-macos-arm64");
        c.setRequestProperty("x-client-version", "v1.3.0");
        c.setRequestProperty("x-client-channel", "official");
        c.setRequestProperty("x-client-os-version", "14.0.0");
    }
}
