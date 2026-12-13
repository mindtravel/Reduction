package com.mindtravel.reduction.platform.windows

import java.io.File
import java.util.Base64

internal fun copyWindowsExport(file: File, usePublishedFile: Boolean, powershell: File): Boolean =
    runExportScript(powershell, windowsExportData(file, usePublishedFile) + """
        |
        |try {
        |    [Windows.Forms.Clipboard]::SetDataObject(${'$'}data, ${'$'}true, 10, 100)
        |    ${'$'}data = [Windows.Forms.Clipboard]::GetDataObject()
        |    ${verifyWindowsExportData()}
        |} finally { if (${'$'}image) { ${'$'}image.Dispose() } }
    """.trimMargin())

internal fun confirmWindowsPrivateJpg(path: String, powershell: File): Boolean {
    val name = Base64.getEncoder().encodeToString(path.toByteArray())
    val script = """
        ${'$'}ErrorActionPreference = 'Stop'
        Add-Type -AssemblyName System.Windows.Forms
        ${'$'}name = [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String('$name'))
        ${'$'}message = "整卡私密「${'$'}name」`n`n仅本次将脱敏 JPG 保存到本机并复制到剪贴板。已标记的私密内容会隐藏，未标记的文字和图片仍可见。卡片隐私设置不变。`n`n是否继续？"
        ${'$'}answer = [Windows.Forms.MessageBox]::Show(${'$'}message, 'Reduction · 仅本次导出 JPG',
            [Windows.Forms.MessageBoxButtons]::YesNo, [Windows.Forms.MessageBoxIcon]::Warning,
            [Windows.Forms.MessageBoxDefaultButton]::Button2, [Windows.Forms.MessageBoxOptions]::DefaultDesktopOnly)
        if (${'$'}answer -eq [Windows.Forms.DialogResult]::Yes) { exit 42 }
        exit 1
    """.trimIndent()
    return runExportScript(powershell, script, success = 42)
}

internal fun windowsExportData(file: File, usePublishedFile: Boolean): String {
    val encodedPath = Base64.getEncoder().encodeToString(file.path.toByteArray())
    val prepare = if (usePublishedFile) """${'$'}file = ${'$'}src""" else """
        ${'$'}dir = Join-Path ([Environment]::GetFolderPath('LocalApplicationData')) 'Reduction\exports'
        [IO.Directory]::CreateDirectory(${'$'}dir) | Out-Null
        ${'$'}file = Join-Path ${'$'}dir ([IO.Path]::GetFileName(${'$'}src))
        [IO.File]::Copy(${'$'}src, ${'$'}file, ${'$'}true)
    """.trimIndent()
    return """
        ${'$'}ErrorActionPreference = 'Stop'
        Add-Type -AssemblyName System.Windows.Forms
        Add-Type -AssemblyName System.Drawing
        ${'$'}src = [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String('$encodedPath'))
        $prepare
        ${'$'}data = New-Object Windows.Forms.DataObject
        ${'$'}paths = New-Object Collections.Specialized.StringCollection
        [void]${'$'}paths.Add(${'$'}file)
        ${'$'}data.SetFileDropList(${'$'}paths)
        if ([IO.Path]::GetExtension(${'$'}file) -in @('.png','.jpg')) {
            ${'$'}image = [Drawing.Bitmap]::FromFile(${'$'}file)
            ${'$'}data.SetImage(${'$'}image)
        }
    """.trimIndent() + "\n"
}

internal fun verifyWindowsExportData() = """
    ${'$'}paths = ${'$'}data.GetData([Windows.Forms.DataFormats]::FileDrop)
    if (${'$'}paths.Count -ne 1 -or ${'$'}paths[0] -ne ${'$'}file) { throw 'Missing exported file' }
    if (${'$'}image) {
        ${'$'}bitmap = ${'$'}data.GetData([Windows.Forms.DataFormats]::Bitmap)
        if (!${'$'}bitmap -or ${'$'}bitmap.Size -ne ${'$'}image.Size) { throw 'Missing exported image' }
    }
""".trimIndent()

private fun runExportScript(powershell: File, script: String, success: Int = 0): Boolean {
    val command = Base64.getEncoder().encodeToString(script.toByteArray(Charsets.UTF_16LE))
    return ProcessBuilder(powershell.path,
        "-NoProfile","-NonInteractive","-STA","-EncodedCommand",command)
        .redirectErrorStream(true).start().let { it.inputStream.readBytes(); it.waitFor() == success }
}
