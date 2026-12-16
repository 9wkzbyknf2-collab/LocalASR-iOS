package org.localasr.android
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream

class ExportFilesTest {
 @Test fun utf8ZipPreservesNamesAndContents(){
  val files=linkedMapOf("五模型投票逐字稿.txt" to "测试内容\n第二行","Paraformer-原始逐字稿.txt" to "原稿","字幕.srt" to "1\n00:00:00,000 --> 00:00:01,000\n测试")
  val out=ByteArrayOutputStream()
  ExportFiles.writeZip(out,files)
  val actual=linkedMapOf<String,String>()
  ZipInputStream(ByteArrayInputStream(out.toByteArray())).use { zip ->
   while(true){val entry=zip.nextEntry?:break;actual[entry.name]=zip.readBytes().toString(Charsets.UTF_8);zip.closeEntry()}
  }
  assertEquals(files,actual)
 }
 @Test fun namesCannotEscapeShareDirectory(){
  assertFalse(ExportFiles.safeName("../test.txt"))
  assertFalse(ExportFiles.safeName("a/b.txt"))
  assertFalse(ExportFiles.safeName("a\\b.txt"))
  assertFalse(ExportFiles.safeName(".."))
  assertTrue(ExportFiles.safeName("五模型投票逐字稿.txt"))
  assertEquals("application/zip",ExportFiles.mime("test.zip"))
  assertEquals("text/plain",ExportFiles.mime("字幕.srt"))
 }
}
