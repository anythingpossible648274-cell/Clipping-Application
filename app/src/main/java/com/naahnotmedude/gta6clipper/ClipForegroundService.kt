publishStatus("Background Local [$clipNum/5]: Rendering $startStr...")

val args = listOf(
    "-y",
    "-ss", startStr,
    "-t", spanSec.toString(),
    "-i", inputFile.absolutePath,
    "-filter_complex", blurFilterComplex,
    "-map", "[vout]",
    "-map", "0:a?",
    "-c:v", "libx264",
    "-preset", "veryfast",
    "-crf", "23",
    "-c:a", "aac",
    "-b:a", "128k",
    "-movflags", "+faststart",
    outFile.absolutePath
)

FFmpeg.getInstance().execute(args)

if (outFile.exists() && outFile.length() > 0) {
    savedList.put(
        JSONObject()
            .put("index", clipNum)
            .put("startSec", startSec)
            .put("endSec", endSec)
            .put("path", outFile.absolutePath)
    )
    clipPrefs.edit().putString(KEY_CLIPS_JSON, savedList.toString()).apply()
    sendProgressBroadcast()
} else {
    publishStatus("Background Local $clipNum/5 did not produce output.")
}
