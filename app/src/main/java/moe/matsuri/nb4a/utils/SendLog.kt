package moe.matsuri.nb4a.utils

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.utils.CrashHandler
import java.io.File
import io.nekohasekai.sagernet.utils.DiagnosticExport

object SendLog {
    val logFile: File
        get() = File(SagerNet.application.cacheDir, "neko.log")

    fun buildLog(summary: String = ""): String = buildString {
        append(CrashHandler.buildReportHeader())
        append(DiagnosticExport.monitoring(summary))
        append("Logcat: \n\n")

        append(systemSummary())
        append("\nCore log\n")
        append(coreSummary())
    }

    fun systemSummary() = runCatching {
        Runtime.getRuntime().exec(arrayOf("logcat", "-d")).inputStream
            .bufferedReader().useLines(DiagnosticExport::summarize)
    }.getOrDefault("[REDACTED]")

    fun coreSummary() = runCatching {
        logFile.bufferedReader().useLines(DiagnosticExport::summarize)
    }.getOrDefault("[REDACTED]")

    // Create full log and send
    fun sendLog(context: Context, title: String, summary: String = "") {
        val logFile = File.createTempFile(
            "$title ",
            ".log",
            File(app.cacheDir, "log").also { it.mkdirs() })

        logFile.writeText(buildLog(summary))

        context.startActivity(
            Intent.createChooser(
                Intent(Intent.ACTION_SEND).setType("text/x-log")
                    .setFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    .putExtra(
                        Intent.EXTRA_STREAM, FileProvider.getUriForFile(
                            context, BuildConfig.APPLICATION_ID + ".cache", logFile
                        )
                    ), context.getString(R.string.abc_shareactionprovider_share_with)
            )
        )
    }
}
