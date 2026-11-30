package com.zenoplayer.app.ui

import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import com.zenoplayer.app.ui.FullScreenActivity
import com.zenoplayer.app.R
import com.zenoplayer.app.report.ErrorReporter
import com.zenoplayer.app.selftest.SelfTest
import kotlinx.coroutines.launch

/**
 * Self-test screen (plan §20): runs the 11 checks, shows the report
 * (what works / what doesn't), and can send it to صحبوش.
 * The self-test is TEMPORARY — removed when the coach asks for it.
 */
class SelfTestActivity : FullScreenActivity() {

    private var lastResult: SelfTest.Result? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_self_test)

        val summary = findViewById<TextView>(R.id.summaryText)
        val results = findViewById<TextView>(R.id.resultsText)
        val sendBtn = findViewById<Button>(R.id.btnSendReport)

        findViewById<Button>(R.id.btnRunTest).setOnClickListener {
            results.text = getString(R.string.self_test_running)
            summary.visibility = View.GONE
            sendBtn.visibility = View.GONE
            lifecycleScope.launch {
                val result = SelfTest.run(this@SelfTestActivity)
                lastResult = result
                summary.visibility = View.VISIBLE
                summary.text = getString(
                    R.string.self_test_done,
                    result.passed, result.failed, result.skipped
                )
                val sb = StringBuilder()
                for (check in result.checks) {
                    val mark = when (check.status) {
                        SelfTest.Status.PASS -> "✅"
                        SelfTest.Status.FAIL -> "❌"
                        SelfTest.Status.SKIP -> "⏭️"
                    }
                    sb.append("$mark ${check.name} — ${check.detail}\n")
                }
                results.text = sb.toString()
                sendBtn.visibility = View.VISIBLE
            }
        }

        sendBtn.setOnClickListener {
            val result = lastResult ?: return@setOnClickListener
            val detail = result.checks.joinToString("\n") {
                "${it.id}:${it.status}:${it.detail}"
            }
            // §22: "report_sent" ONLY after a successful enqueue —
            // the old code toasted success unconditionally.
            val ok = ErrorReporter.enqueueReport(
                this, "self-test",
                "Self-test: ${result.passed} passed, ${result.failed} failed, ${result.skipped} skipped",
                extra = mapOf("detail" to detail)
            )
            if (ok) {
                ErrorReporter.flushPendingReports(this)
                Toast.makeText(this, R.string.report_sent, Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, R.string.report_failed, Toast.LENGTH_LONG).show()
            }
        }
    }
}
