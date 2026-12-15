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

import android.app.Service
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.os.IBinder
import android.os.PowerManager
import android.os.Build

class TranscriptionService: Service() {
 data class Snapshot(val running:Boolean=false,val status:String="请选择录音或视频",val progress:Int=0,val output:String="",val results:Map<String,String> = emptyMap())
 companion object {
  @Volatile var snapshot=Snapshot()
   private set
  private const val CHANNEL="localasr_transcription"
  private const val ID=173
  const val STOP="org.localasr.android.STOP"
  const val PREPARE="org.localasr.android.PREPARE"
 }
 @Volatile private var cancelled=false
 private var worker:Thread?=null
 private var wake:PowerManager.WakeLock?=null
 private val manager get()=getSystemService(NotificationManager::class.java)
 override fun onBind(intent:Intent?):IBinder?=null
 override fun onCreate(){super.onCreate(); manager.createNotificationChannel(NotificationChannel(CHANNEL,"本地转录",NotificationManager.IMPORTANCE_LOW))}
 private fun notification(s:Snapshot,ongoing:Boolean):Notification {
  val open=PendingIntent.getActivity(this,0,Intent(this,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
  val stop=PendingIntent.getService(this,1,Intent(this,TranscriptionService::class.java).setAction(STOP),PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
  val b=Notification.Builder(this,CHANNEL).setSmallIcon(android.R.drawable.ic_media_play).setContentTitle("LocalASR 本地转录").setContentText(s.status).setContentIntent(open).setOnlyAlertOnce(true).setOngoing(ongoing)
  if(ongoing)b.setProgress(100,s.progress,s.progress==0).addAction(Notification.Action.Builder(android.R.drawable.ic_delete,"停止",stop).build())
  return b.build()
 }
 override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int {
  if(intent?.action==STOP){cancelled=true;if(worker==null)stopSelf();return START_NOT_STICKY}
  if(worker!=null)return START_NOT_STICKY
  val u=intent?.data
  val preparing=intent?.action==PREPARE
  if(u==null&&!preparing){stopSelf();return START_NOT_STICKY}
  cancelled=false
  snapshot=Snapshot(true,if(preparing)"准备 NPU 模型…" else "启动五模型 NPU 转录…")
  startForeground(ID,notification(snapshot,true))
  try {
   wake=getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"LocalASR:Transcription").apply {setReferenceCounted(false);acquire(6L*60*60*1000)}
   worker=Thread { if(preparing)prepare() else process(requireNotNull(u)) }.also {it.start()}
  } catch(e:Throwable){snapshot=Snapshot(status="启动失败："+e.message);finish()}
  return START_NOT_STICKY
 }
 private fun checkCancelled(){if(cancelled)throw InterruptedException("已停止转录")}
 private fun finish(){
  try{wake?.let {if(it.isHeld)it.release()}}finally{wake=null}
  stopForeground(STOP_FOREGROUND_REMOVE)
  try{manager.notify(ID+1,notification(snapshot,false))}catch(_:Exception){}
  stopSelf()
 }
 override fun onDestroy(){cancelled=true;wake?.let {if(it.isHeld)it.release()};super.onDestroy()}
 private fun update(message:String,pct:Int,preview:String=snapshot.output){
  snapshot=Snapshot(true,message,pct.coerceIn(0,99),preview)
  try{manager.notify(ID,notification(snapshot,true))}catch(_:Exception){}
 }
 private fun prepare(){
  try{NpuModels.prepare(this,{checkCancelled()}){msg,pct->update(msg,pct)};snapshot=Snapshot(status="五个 NPU 模型已安装；可完全离线转录",progress=100)}
  catch(e:Throwable){snapshot=Snapshot(status=if(cancelled)"模型安装已停止；已校验的模型保留" else "模型准备失败："+(e.message?:e.toString()))}
  finally{finish()}
 }
 private fun thermalPause(){
  if(Build.VERSION.SDK_INT<29)return
  val pm=getSystemService(PowerManager::class.java)
  val prior=snapshot.status;var paused=false
  while(pm.currentThermalStatus>=PowerManager.THERMAL_STATUS_SEVERE){
   checkCancelled();if(!paused){paused=true;update("设备温度过高，自动等待降温",snapshot.progress)}
   Thread.sleep(1000)
  }
  if(paused)update(prior,snapshot.progress)
 }
 private fun ts(v:Double):String {val n=(v*1000).toLong();return String.format(Locale.US,"%02d:%02d:%02d,%03d",n/3600000,n/60000%60,n/1000%60,n%1000)}
 private fun clean(s:String)=s.replace(Regex("(^|[，。！？；、\\s])(?:嗯+|呃+|额+)(?=[，。！？；、\\s]|$)"),"$"+"1")
 data class Segment(val begin:Double,val end:Double)
 private fun process(u:Uri){
  try{
   require(NpuModels.supported()){"设备不是 SM8850："+NpuModels.device()}
   require(NpuModels.allReady(this)){"请先安装五个 NPU 模型"}
   val times=mutableListOf<Segment>()
   val transcripts=mutableListOf<List<String>>()
   val report=StringBuilder("设备：").appendLine(NpuModels.device()).appendLine("模型推理：QNN HTP / v81；不启用 CPU 或 GPU 推理回退。实际设备执行后端待真机日志验证。")
   val begin=android.os.SystemClock.elapsedRealtime()
   for((index,pack) in NpuModels.packs.withIndex()){
    checkCancelled();thermalPause();update("加载 "+pack.name+" / NPU（"+(index+1)+"/5）",index*20)
    val out=mutableListOf<String>();var seconds=0.0
    val t0=android.os.SystemClock.elapsedRealtime()
    NpuModels.engine(this,pack).use{engine->
     decode(u){a,rate,total->
      checkCancelled();thermalPause()
      val start=seconds;seconds+=a.size.toDouble()/rate
      if(index==0)times.add(Segment(start,seconds))
      else {val ref=times.getOrNull(out.size)?:error("音频分片数不一致");require(kotlin.math.abs(ref.begin-start)<0.02&&kotlin.math.abs(ref.end-seconds)<0.02){"音频分片时间不一致"}}
      // Avoid hallucination on digital silence only; ordinary quiet speech is still included.
      val text=if(a.all{kotlin.math.abs(it)<0.000001f})"" else engine.recognize(a,rate)
      out.add(text)
      val pct=index*20+if(total>0)(seconds/total*20).toInt().coerceIn(0,19) else 0
      update(pack.name+" · "+(index+1)+"/5 · "+ts(seconds),pct,if(index==0)out.takeLast(30).joinToString("\n") else snapshot.output)
     }
    }
    require(out.size==times.size){"音频分片数不一致"}
    transcripts.add(out)
    report.appendLine(pack.name+"：请求 QNN HTP，"+out.size+" 段，耗时 "+(android.os.SystemClock.elapsedRealtime()-t0)/1000.0+" 秒")
   }
   require(times.isNotEmpty()){"没有可转录音频"}
   update("五模型对齐投票中…",99)
   val raw=StringBuilder();val srt=StringBuilder();val edited=StringBuilder();val check=StringBuilder();var count=0
   for(i in times.indices){
    checkCancelled();val variants=transcripts.map{it[i]}
    val vote=Consensus.vote(variants);val line=clean(vote.text).ifBlank{vote.text}
    raw.appendLine(variants[0])
    if(line.isNotBlank()){count++;edited.appendLine(line);srt.appendLine(count).appendLine(ts(times[i].begin)+" --> "+ts(times[i].end)).appendLine(line).appendLine()}
    if(vote.uncertain){check.appendLine(ts(times[i].begin)+" --> "+ts(times[i].end));NpuModels.packs.forEachIndexed{j,p->check.appendLine(p.name+"："+variants[j])}; check.appendLine("投票："+line).appendLine()}
   }
   report.appendLine("音频秒："+times.last().end).appendLine("总耗时秒："+(android.os.SystemClock.elapsedRealtime()-begin)/1000.0)
   val results=linkedMapOf("五模型投票逐字稿.txt" to edited.toString(),"Paraformer原始逐字稿.txt" to raw.toString(),"字幕.srt" to srt.toString(),"待核对.txt" to check.toString(),"性能报告.txt" to report.toString())
   NpuModels.packs.forEachIndexed{j,p->results[p.name+"-原始逐字稿.txt"]=transcripts[j].joinToString("\n")}
   // Completed exports survive Activity recreation and process restarts.
   val saved=java.io.File(filesDir,"last-results");saved.mkdirs()
   for((name,body) in results)java.io.File(saved,name).writeText(body)
   snapshot=Snapshot(false,"完成 · 五模型 NPU 投票 · "+count+" 段",100,edited.toString(),results)
  }catch(e:Throwable){snapshot=snapshot.copy(running=false,status=if(cancelled)"已停止转录" else "NPU 转录失败（未自动改用 CPU/GPU）："+e.toString())}
  finally{finish()}
 }
 private fun decode(u:Uri, consume:(FloatArray,Int,Double)->Unit){
  val ex=MediaExtractor(); var codec:MediaCodec?=null
  try {
   ex.setDataSource(this,u,null)
   val i=(0 until ex.trackCount).firstOrNull{ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/")==true}?:error("没有音轨")
   ex.selectTrack(i); val f=ex.getTrackFormat(i); var rate=f.getInteger(MediaFormat.KEY_SAMPLE_RATE); var ch=f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
   val total=if(f.containsKey(MediaFormat.KEY_DURATION))f.getLong(MediaFormat.KEY_DURATION)/1e6 else 0.0
   val c=MediaCodec.createDecoderByType(f.getString(MediaFormat.KEY_MIME)!!); codec=c; c.configure(f,null,null,0); c.start()
   var inputDone=false; var done=false; val info=MediaCodec.BufferInfo(); var chunk=FloatArray(rate*9); var pos=0; var encoding=2
   fun emitFull(){
    // Look for a quiet 25 ms boundary in the last 1.3 s; carry remaining samples forward.
    val frame=(rate/40).coerceAtLeast(1);var cut=chunk.size;var best=Float.MAX_VALUE
    val from=(rate*78/10).coerceAtMost(chunk.size-frame)
    for(k in from until chunk.size-frame step frame){var e=0f;for(j in k until k+frame)e+=chunk[j]*chunk[j];if(e<best){best=e;cut=k+frame/2}}
    if(cut<rate*7)cut=chunk.size
    consume(chunk.copyOf(cut),rate,total)
    val remain=chunk.size-cut;val next=FloatArray(rate*9);chunk.copyInto(next,0,cut,chunk.size);chunk=next;pos=remain
   }
   while(!done){
    checkCancelled()
    if(!inputDone){val idx=c.dequeueInputBuffer(10000); if(idx>=0){ val b=c.getInputBuffer(idx)!!; val n=ex.readSampleData(b,0); if(n<0){c.queueInputBuffer(idx,0,0,0,MediaCodec.BUFFER_FLAG_END_OF_STREAM);inputDone=true}else{c.queueInputBuffer(idx,0,n,ex.sampleTime,0);ex.advance()} }}
    val idx=c.dequeueOutputBuffer(info,10000)
    if(idx==MediaCodec.INFO_OUTPUT_FORMAT_CHANGED){val o=c.outputFormat; rate=o.getInteger(MediaFormat.KEY_SAMPLE_RATE);ch=o.getInteger(MediaFormat.KEY_CHANNEL_COUNT);encoding=if(o.containsKey(MediaFormat.KEY_PCM_ENCODING))o.getInteger(MediaFormat.KEY_PCM_ENCODING) else 2; require(encoding==2||encoding==4){"不支持的 PCM 格式"}; if(pos==0)chunk=FloatArray(rate*9)}
    if(idx>=0){val b=c.getOutputBuffer(idx)!!; b.position(info.offset);b.limit(info.offset+info.size);b.order(ByteOrder.LITTLE_ENDIAN);val bytes=if(encoding==4)4 else 2
     while(b.remaining()>=ch*bytes){var sum=0f;repeat(ch){sum+=if(encoding==4)b.float else b.short/32768f};chunk[pos++]=sum/ch;if(pos==chunk.size){emitFull()}}
     done=(info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM)!=0;c.releaseOutputBuffer(idx,false)
    }
   }
   if(pos>0)consume(chunk.copyOf(pos),rate,total)
  }finally{codec?.release();ex.release()}
 }
}
