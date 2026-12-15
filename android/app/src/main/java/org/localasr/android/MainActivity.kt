package org.localasr.android
import android.app.Activity
import android.os.Bundle
import android.content.Intent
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
 private lateinit var parallel:CheckBox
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
  root.addView(TextView(this).apply{text="LocalASR · SM8850 NPU 0.5 完整离线版";textSize=24f})
  root.addView(TextView(this).apply{text=NpuModels.device()+"\n五个模型已经内置；首次仅本地解压校验，无需联网。";textSize=14f})
  prepare=Button(this).apply{text="解压 / 检查五个内置模型";setOnClickListener{startForegroundService(Intent(this@MainActivity,TranscriptionService::class.java).setAction(TranscriptionService.PREPARE))}};root.addView(prepare)
  pick=Button(this).apply{text="导入录音或视频";setOnClickListener{startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply{type="*/*";addCategory(Intent.CATEGORY_OPENABLE);putExtra(Intent.EXTRA_MIME_TYPES,arrayOf("audio/*","video/*"))},1)}};root.addView(pick)
  parallel=CheckBox(this).apply{text="双模型并行（实验，仍使用 NPU）";isChecked=false};root.addView(parallel)
  highPerformance=CheckBox(this).apply{text="NPU 高性能模式（可关闭以省电）";isChecked=true};root.addView(highPerformance)
  battery=Button(this).apply{text="检查后台电池限制";setOnClickListener{try{startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))}catch(_:Exception){startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:"+packageName)))}}};root.addView(battery)
  start=Button(this).apply{text="开始五模型 NPU 转录";setOnClickListener{
   val u=uri?:return@setOnClickListener
   start.isEnabled=false;pick.isEnabled=false;save.isEnabled=false
   val i=Intent(this@MainActivity,TranscriptionService::class.java).setData(u).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).putExtra(TranscriptionService.PARALLEL,parallel.isChecked).putExtra(TranscriptionService.PERF,highPerformance.isChecked)
   try{startForegroundService(i)}catch(e:Exception){status.text=e.toString();start.isEnabled=true;pick.isEnabled=true}
  }};root.addView(start)
  stop=Button(this).apply{text="停止转录";setOnClickListener{startService(Intent(this@MainActivity,TranscriptionService::class.java).setAction(TranscriptionService.STOP))}};root.addView(stop)
  progress=ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal).apply{max=100};root.addView(progress)
  status=TextView(this).apply{text="锁屏运行需系统允许后台；可导出实时诊断";textSize=16f};root.addView(status)
  save=Button(this).apply{text="导出逐字稿 / 实时诊断";setOnClickListener{
   val names=resultFiles().keys.toTypedArray();if(names.isEmpty())return@setOnClickListener
   android.app.AlertDialog.Builder(this@MainActivity).setItems(names){_,i->pending=names[i];startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply{type="text/plain";addCategory(Intent.CATEGORY_OPENABLE);putExtra(Intent.EXTRA_TITLE,pending)},2)}.show()
  }};root.addView(save)
  output=TextView(this).apply{textSize=16f;setTextIsSelectable(true)}
  root.addView(ScrollView(this).apply{addView(output)},LinearLayout.LayoutParams(-1,0,1f))
  setContentView(root);render()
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
  val d=java.io.File(filesDir,TranscriptionService.DIAGNOSTICS)
  if(d.isFile)result[d.name]=d.readText()
  return result
 }
 private fun render(){
  val s=TranscriptionService.snapshot
  prepare.isEnabled=!s.running&&NpuModels.supported();pick.isEnabled=!s.running;start.isEnabled=!s.running&&uri!=null&&NpuModels.allReady(this)&&NpuModels.supported();stop.isEnabled=s.running;parallel.isEnabled=!s.running;highPerformance.isEnabled=!s.running;save.isEnabled=java.io.File(filesDir,TranscriptionService.DIAGNOSTICS).isFile||(!s.running&&(s.results.isNotEmpty()||(java.io.File(filesDir,"last-results").listFiles()?.isNotEmpty()==true)))
  val pm=getSystemService(android.os.PowerManager::class.java);battery.text=if(pm.isIgnoringBatteryOptimizations(packageName))"系统电池优化：已豁免（仍需检查 HyperOS）" else "系统电池优化：点击检查 / 关闭限制"
  if(last!==s){last=s;status.text=s.status;output.text=s.output;progress.progress=s.progress}
 }
 override fun onActivityResult(req:Int,res:Int,data:Intent?){
  super.onActivityResult(req,res,data);if(res!=RESULT_OK)return
  val u=data?.data?:return
  if(req==1){uri=u;try{contentResolver.takePersistableUriPermission(u,Intent.FLAG_GRANT_READ_URI_PERMISSION)}catch(_:Exception){};render();status.text="已选择文件，支持锁屏转录"}
  if(req==2){try{val text=resultFiles()[pending]?:error("结果不可用");contentResolver.openOutputStream(u)?.use{it.write(text.toByteArray(Charsets.UTF_8))};status.text="已导出 "+pending}catch(e:Exception){status.text=e.toString()}}
 }
}
