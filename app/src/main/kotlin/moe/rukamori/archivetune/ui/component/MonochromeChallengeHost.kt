/*
 * ArchiveTune (2026)
 * © Rukamori — github.com/rukamori
 * GPL-3.0 License | Contributors: see git history
 * Do not remove or alter this notice. - Per GPL-3.0 Section 4 & Section 5
 */

package moe.rukamori.archivetune.ui.component

import android.annotation.SuppressLint
import android.graphics.Color as AColor
import android.webkit.WebView
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import moe.rukamori.archivetune.R
import moe.rukamori.archivetune.modules.MonochromePlaybackSession
import moe.rukamori.archivetune.modules.MonochromePlaybackSession.Challenge

private fun MonochromePlaybackSession.onBridgeMessage(raw: String) {
    val kind = raw.substringBefore(':')
    val value = raw.substringAfter(':', "")
    when (kind) {
        "token" -> onToken(value)
        "state" -> onChallengeState(value == "interactive")
        "error" -> onChallengeError()
    }
}

private val HOOK =
    """
    (function () {
      var notify = function (fn, arg) { try { MonoNative.postMessage(fn + ':' + (arg == null ? '' : String(arg))); } catch (e) {} };
      var wrap = function (ts) {
        if (!ts || ts.__mono || typeof ts.render !== 'function') return ts;
        var render = ts.render;
        ts.render = function (el, opts) {
          var o = Object.assign({}, opts || {});
          var cb = o.callback, bi = o['before-interactive-callback'], ai = o['after-interactive-callback'], ec = o['error-callback'];
          o.callback = function (t) { notify('token', t); if (cb) return cb(t); };
          o['before-interactive-callback'] = function () { notify('state', 'interactive'); if (bi) return bi(); };
          o['after-interactive-callback'] = function () { notify('state', 'idle'); if (ai) return ai(); };
          o['error-callback'] = function (c) { notify('error', c); if (ec) return ec(c); };
          return render.call(this, el, o);
        };
        ts.__mono = true;
        return ts;
      };
      var onload;
      try {
        Object.defineProperty(window, 'onTurnstile', {
          configurable: true,
          get: function () { return onload; },
          set: function (fn) { onload = function () { wrap(window.turnstile); return fn.apply(this, arguments); }; }
        });
      } catch (e) {}
    })();
    """.trimIndent()

/**
 * Small bottom card plus hidden WebView that completes Monochrome's Turnstile check. The WebView
 * is only shown if Cloudflare asks for interaction; otherwise it stays off-screen and finishes
 * silently while playback is being prepared.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun MonochromeChallengeHost(
    session: MonochromePlaybackSession,
    modifier: Modifier = Modifier,
) {
    val state by session.challenge.collectAsStateWithLifecycle()
    val running = state == Challenge.RUNNING || state == Challenge.INTERACTIVE
    val showCard = state == Challenge.INTERACTIVE || state == Challenge.FAILED

    Box(modifier.fillMaxWidth(), contentAlignment = Alignment.BottomCenter) {
        if (showCard) {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                tonalElevation = 6.dp,
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text =
                            stringResource(
                                if (state == Challenge.FAILED) {
                                    R.string.monochrome_challenge_failed_title
                                } else {
                                    R.string.monochrome_challenge_title
                                },
                            ),
                        style = MaterialTheme.typography.titleSmall,
                    )
                    if (state == Challenge.FAILED) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = stringResource(R.string.monochrome_challenge_failed_body),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                        Row(Modifier.fillMaxWidth()) {
                            Spacer(Modifier.weight(1f))
                            TextButton(onClick = { session.dismissFailure() }) {
                                Text(stringResource(R.string.monochrome_challenge_dismiss))
                            }
                            TextButton(onClick = { session.retry() }) {
                                Text(stringResource(R.string.monochrome_challenge_retry))
                            }
                        }
                    } else {
                        Spacer(Modifier.height(75.dp))
                    }
                }
            }
        }
        if (running) {
            AndroidView(
                factory = { ctx ->
                    WebView(ctx).apply {
                        setBackgroundColor(AColor.TRANSPARENT)
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.allowFileAccess = false
                        settings.allowContentAccess = false
                        val origins = setOf("https://monochrome.st")
                        if (
                            WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) &&
                            WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
                        ) {
                            WebViewCompat.addWebMessageListener(this, "MonoNative", origins) { _, message, _, isMainFrame, _ ->
                                if (isMainFrame) message.data?.let(session::onBridgeMessage)
                            }
                            WebViewCompat.addDocumentStartJavaScript(this, HOOK, origins)
                        } else {
                            session.onChallengeError()
                        }
                        loadUrl(MonochromePlaybackSession.CHALLENGE_URL)
                    }
                },
                onRelease = { it.destroy() },
                modifier =
                    Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 16.dp)
                        .offset { if (state == Challenge.INTERACTIVE) IntOffset.Zero else IntOffset(0, 100_000) }
                        .size(300.dp, 65.dp),
            )
        }
    }
}
