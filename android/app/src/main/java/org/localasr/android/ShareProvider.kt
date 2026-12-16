package org.localasr.android

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

object ExportFiles {
 fun safeName(name:String)=name.isNotEmpty()&&name!="."&&name!=".."&&!name.contains('/')&&!name.contains('\\')&&!name.contains('\u0000')
 fun mime(name:String)=if(name.endsWith(".zip",ignoreCase=true))"application/zip" else "text/plain"
 fun writeZip(out:OutputStream,files:Map<String,String>){
  require(files.isNotEmpty()){"没有可导出的文件"}
  ZipOutputStream(out).use{zip->
   for((name,text) in files){
    require(safeName(name)){"非法文件名"}
    zip.putNextEntry(ZipEntry(name))
    zip.write(text.toByteArray(Charsets.UTF_8))
    zip.closeEntry()
   }
  }
 }
}

/** Only URI-granted, read-only files located under this app's share cache. */
class ShareProvider:ContentProvider(){
 override fun onCreate()=true
 private fun resolve(uri:Uri):File{
  val c=context?:throw FileNotFoundException()
  val parts=uri.pathSegments
  if(uri.authority!=c.packageName+".shared-results"||parts.size!=2||!parts[0].matches(Regex("[0-9a-fA-F-]{36}"))||!ExportFiles.safeName(parts[1]))throw FileNotFoundException()
  val base=File(c.cacheDir,"shared-results").canonicalFile
  val folder=File(base,parts[0]).canonicalFile
  val file=File(folder,parts[1]).canonicalFile
  if(folder.parentFile!=base||file.parentFile!=folder||!file.isFile)throw FileNotFoundException()
  return file
 }
 override fun getType(uri:Uri):String=ExportFiles.mime(resolve(uri).name)
 override fun openFile(uri:Uri,mode:String):ParcelFileDescriptor{
  if(mode!="r")throw FileNotFoundException("Read-only")
  return ParcelFileDescriptor.open(resolve(uri),ParcelFileDescriptor.MODE_READ_ONLY)
 }
 override fun query(uri:Uri,projection:Array<out String>?,selection:String?,selectionArgs:Array<out String>?,sortOrder:String?):Cursor{
  val f=resolve(uri)
  val columns=projection?.map{it}?.toTypedArray()?:arrayOf(OpenableColumns.DISPLAY_NAME,OpenableColumns.SIZE)
  val row=columns.map{when(it){OpenableColumns.DISPLAY_NAME->f.name;OpenableColumns.SIZE->f.length();else->null}}.toTypedArray()
  return MatrixCursor(columns).apply{addRow(row)}
 }
 override fun insert(uri:Uri,values:ContentValues?):Uri?=throw UnsupportedOperationException("Read-only")
 override fun delete(uri:Uri,selection:String?,selectionArgs:Array<out String>?):Int=throw UnsupportedOperationException("Read-only")
 override fun update(uri:Uri,values:ContentValues?,selection:String?,selectionArgs:Array<out String>?):Int=throw UnsupportedOperationException("Read-only")
}
