package org.localasr.android
import android.app.Activity
import android.os.Bundle
import android.content.Intent
import android.content.ClipData
import android.app.AlertDialog
import android.os.PowerManager
import android.provider.Settings
import java.io.File
import java.util.UUID
import android.net.Uri
import android.media.MediaExtractor
import android.media.MediaCodec
import android.media.MediaFormat
import android.widget.*
import android.view.ViewGroup
import com.k2fsa.sherpa.onnx.*
import java.nio.ByteOrder
import java.util.Locale

import android.os.Handler
import android.os.Looper
import android.os.Build

class MainActivity: Activity() {
 private lateinit var status:TextView
 private lateinit var output:TextView
 private lateinit var start:Button
 private lateinit var pick:Button
 private lateinit var save:Button
 private lateinit var stop:Button
 private lateinit var prepare:Button
 private lateinit var progress:ProgressBar
 private lateinit var schedule:Spinner
 private lateinit var share:Button
 private var modelsReady=false
 private lateinit var highPerformance:CheckBox
 private lateinit var battery:Button
 private var uri:Uri?=null
 private var pending=""
 private var last:TranscriptionService.Snapshot?=null
 private val handler=Handler(Looper.getMainLooper())
 private val refresh=object:Runnable{
  override fun run(){render();handler.postDelayed(this,600)}
 }
 override fun onCreate(state:Bundle?){
  super.onCreate(state)
  uri=state?.getString("uri")?.let{Uri.parse(it)}
  pending=state?.getString("pending")?:""
  val root=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setPadding(32,32,32,32)}
  root.addView(TextView(this).apply{text="LocalASR · SM8850 NPU 0.6 完整离线版";textSize=24f})
  root.addView(TextView(this).apply{text=NpuModels.device()+"\n五个模型已经内置；首次仅本地解压校验，无需联网。";textSize=14f})
  prepare=Button(this).apply{text="解压 / 检查五个内置模型";setOnClickListener{startForegroundService(Intent(this@MainActivity,TranscriptionService::class.java).setAction(TranscriptionService.PREPARE))}};root.addView(prepare)
  pick=Button(this).apply{text="导入录音或视频";setOnClickListener{startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply{type="*/*";addCategory(Intent.CATEGORY_OPENABLE);putExtra(Intent.EXTRA_MIME_TYPES,arrayOf("audio/*","video/*"))},1)}};root.addView(pick)
  schedule=Spinner(this).apply{
   adapter=ArrayAdapter(this@MainActivity,android.R.layout.simple_spinner_dropdown_item,listOf("智能并行（推荐）","全部顺序运行","全程双模型并行（实验）"))
   setSelection(0)
  };root.addView(schedule)
  highPerformance=CheckBox(this).apply{text="NPU 高性能模式（可关闭以省电）";isChecked=true};root.addView(highPerformance)
  battery=Button(this).apply{text="检查后台电池限制";setOnClickListener{batterySettings()}};root.addView(battery)
  start=Button(this).apply{text="开始五模型 NPU 转录";setOnClickListener{
   val u=uri?:return@setOnClickListener
   if(!getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)){
    AlertDialog.Builder(this@MainActivity).setTitle("后台权限检查").setMessage("系统电池优化尚未豁免，锁屏可能暂停转录。建议允许无限制耗电，并在 HyperOS 开启自启动、锁定后台。")
     .setPositiveButton("检查设置"){_,_->batterySettings()}.setNegativeButton("仍然开始"){_,_->launchTranscription(u)}.show()
   }else launchTranscription(u)
  }};root.addView(start)
  stop=Button(this).apply{text="停止转录";setOnClickListener{startService(Intent(this@MainActivity,TranscriptionService::class.java).setAction(TranscriptionService.STOP))}};root.addView(stop)
  progress=ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal).apply{max=100};root.addView(progress)
  status=TextView(this).apply{text="锁屏运行需系统允许后台；可导出实时诊断";textSize=16f};root.addView(status)
  val actions=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL}
  share=Button(this).apply{text="一键分享逐字稿";setOnClickListener{try{val docs=transcriptFiles(resultFiles());if(docs.isNotEmpty())shareFiles(docs,false)}catch(e:Exception){status.text="分享失败："+e.message}}};actions.addView(share,LinearLayout.LayoutParams(0,-2,1f))
  save=Button(this).apply{text="更多导出 / 分享";setOnClickListener{showExportOptions()}};actions.addView(save,LinearLayout.LayoutParams(0,-2,1f))
  root.addView(actions)
  output=TextView(this).apply{textSize=16f;setTextIsSelectable(true)}
  root.addView(ScrollView(this).apply{addView(output)},LinearLayout.LayoutParams(-1,0,1f))
  setContentView(root);modelsReady=NpuModels.allReady(this);render()
  if(Build.VERSION.SDK_INT>=33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)!=android.content.pm.PackageManager.PERMISSION_GRANTED)requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),3)
 }
 override fun onStart(){super.onStart();render();handler.post(refresh)}
 override fun onStop(){handler.removeCallbacks(refresh);super.onStop()}
 override fun onSaveInstanceState(out:Bundle){super.onSaveInstanceState(out);out.putString("uri",uri?.toString());out.putString("pending",pending)}
 private fun resultFiles():Map<String,String>{
  val s=TranscriptionService.snapshot
  val result=linkedMapOf<String,String>()
  if(!s.running){
   if(s.results.isNotEmpty())result.putAll(s.results)
   else java.io.File(filesDir,"last-results").listFiles()?.filter{it.isFile}?.forEach{result[it.name]=it.readText()}
  }
  result.remove("Paraformer原始逐字稿.txt")
  val d=java.io.File(filesDir,TranscriptionService.DIAGNOSTICS)
  if(d.isFile)result[d.name]=d.readText()
  return result
 }
 private fun render(){
  val s=TranscriptionService.snapshot
  if(last!==s&&!s.running)modelsReady=NpuModels.allReady(this)
  val hasResults=!s.running&&(s.results.isNotEmpty()||(File(filesDir,"last-results").listFiles()?.any{it.name.endsWith(".txt")&&it.name!="Paraformer原始逐字稿.txt"}==true))
  prepare.isEnabled=!s.running&&NpuModels.supported();pick.isEnabled=!s.running;start.isEnabled=!s.running&&uri!=null&&modelsReady&&NpuModels.supported();stop.isEnabled=s.running;schedule.isEnabled=!s.running;highPerformance.isEnabled=!s.running;share.isEnabled=hasResults;save.isEnabled=File(filesDir,TranscriptionService.DIAGNOSTICS).isFile||hasResults
  val pm=getSystemService(android.os.PowerManager::class.java);battery.text=if(pm.isIgnoringBatteryOptimizations(packageName))"系统电池优化：已豁免（仍需检查 HyperOS）" else "系统电池优化：点击检查 / 关闭限制"
  if(last!==s){last=s;status.text=s.status;output.text=s.output;progress.progress=s.progress}
 }
 override fun onActivityResult(req:Int,res:Int,data:Intent?){
  super.onActivityResult(req,res,data);if(res!=RESULT_OK)return
  val u=data?.data?:return
  if(req==1){uri=u;try{contentResolver.takePersistableUriPermission(u,Intent.FLAG_GRANT_READ_URI_PERMISSION)}catch(_:Exception){};render();status.text="已选择文件，支持锁屏转录"}
  if(req==2){try{
   val files=resultFiles()
   val stream=contentResolver.openOutputStream(u)?:error("无法打开导出文件")
   stream.use{out->if(pending==ZIP_NAME)ExportFiles.writeZip(out,files) else out.write((files[pending]?:error("结果不可用")).toByteArray(Charsets.UTF_8))}
   status.text="已导出 "+pending
  }catch(e:Exception){status.text="导出失败："+e.message}}
 }

 private val ZIP_NAME="LocalASR-转录结果.zip"
 private fun batterySettings(){
  try{
   if(!getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName))
    startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,Uri.parse("package:"+packageName)))
   else startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:"+packageName)))
  }catch(_:Exception){try{startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))}catch(_:Exception){startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:"+packageName)))}}
 }
 private fun launchTranscription(u:Uri){
  start.isEnabled=false;pick.isEnabled=false;save.isEnabled=false;share.isEnabled=false
  val i=Intent(this,TranscriptionService::class.java).setData(u).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
   .putExtra(TranscriptionService.SCHEDULE,schedule.selectedItemPosition).putExtra(TranscriptionService.PERF,highPerformance.isChecked)
  try{startForegroundService(i)}catch(e:Exception){status.text=e.toString();render()}
 }
 private fun transcriptFiles(files:Map<String,String>)=files.filterKeys{it!="性能报告.txt"&&it!=TranscriptionService.DIAGNOSTICS}
 private fun exportToDevice(name:String){
  pending=name
  startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply{type=ExportFiles.mime(name);addCategory(Intent.CATEGORY_OPENABLE);putExtra(Intent.EXTRA_TITLE,name)},2)
 }
 private fun showExportOptions(){
  val files=resultFiles();if(files.isEmpty())return
  val options=if(transcriptFiles(files).isEmpty()) arrayOf("保存单个文件","分享单个文件") else arrayOf("保存单个文件","分享单个文件","保存全部结果 ZIP","分享全部结果 ZIP","分享多个逐字稿（选应用）")
  AlertDialog.Builder(this).setTitle("导出或分享").setItems(options){_,index->
   try{when(index){
    0,1->{
     val names=files.keys.toTypedArray()
     AlertDialog.Builder(this).setTitle(if(index==0)"选择保存文件" else "选择分享文件").setItems(names){_,n->
      try{if(index==0)exportToDevice(names[n]) else shareFiles(mapOf(names[n] to files.getValue(names[n])),false)}catch(e:Exception){status.text="操作失败："+e.message}
     }.show()
    }
    2->exportToDevice(ZIP_NAME)
    3->shareFiles(files,true)
    4->shareFiles(transcriptFiles(files),false)
   }}catch(e:Exception){status.text="操作失败："+e.message}
  }.show()
 }
 private fun shareFiles(files:Map<String,String>,zip:Boolean){
  require(files.isNotEmpty()){"暂无可分享文件"}
  val root=File(cacheDir,"shared-results").apply{mkdirs()}
  val cutoff=System.currentTimeMillis()-7L*24*60*60*1000
  root.listFiles()?.filter{it.lastModified()<cutoff}?.forEach{it.deleteRecursively()}
  val folder=File(root,UUID.randomUUID().toString());require(folder.mkdirs())
  val names=if(zip){
   File(folder,ZIP_NAME).outputStream().use{ExportFiles.writeZip(it,files)}
   listOf(ZIP_NAME)
  }else{
   files.forEach{(name,text)->require(ExportFiles.safeName(name));File(folder,name).writeText(text)}
   files.keys.toList()
  }
  val uris=ArrayList(names.map{Uri.Builder().scheme("content").authority(packageName+".shared-results").appendPath(folder.name).appendPath(it).build()})
  val send=Intent(if(uris.size==1)Intent.ACTION_SEND else Intent.ACTION_SEND_MULTIPLE).apply{
   type=if(zip)"application/zip" else "text/plain"
   if(uris.size==1)putExtra(Intent.EXTRA_STREAM,uris[0]) else putParcelableArrayListExtra(Intent.EXTRA_STREAM,uris)
   clipData=ClipData.newRawUri("LocalASR",uris[0]).apply{uris.drop(1).forEach{addItem(ClipData.Item(it))}}
   addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
  }
  startActivity(Intent.createChooser(send,"分享至 ChatGPT 或其他应用"))
 }
}
