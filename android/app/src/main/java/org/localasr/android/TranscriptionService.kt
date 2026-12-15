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
  if(intent?.action==STOP){cancelled=true;return START_NOT_STICKY}
  if(worker!=null)return START_NOT_STICKY
  val u=intent?.data
  if(u==null){stopSelf();return START_NOT_STICKY}
  cancelled=false
  snapshot=Snapshot(true,"加载离线模型…")
  startForeground(ID,notification(snapshot,true))
  try {
   wake=getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"LocalASR:Transcription").apply {setReferenceCounted(false);acquire(6L*60*60*1000)}
   worker=Thread { process(u) }.also {it.start()}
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
 private fun recognizer(whisper:Boolean):OfflineRecognizer {
  val m=if(whisper) OfflineModelConfig(whisper=OfflineWhisperModelConfig(encoder="whisper-encoder.onnx",decoder="whisper-decoder.onnx",language="zh",task="transcribe"),tokens="whisper-tokens.txt",numThreads=4,modelType="whisper") else OfflineModelConfig(paraformer=OfflineParaformerModelConfig(model="paraformer.onnx"),tokens="paraformer-tokens.txt",numThreads=4,modelType="paraformer")
  return OfflineRecognizer(assetManager=assets,config=OfflineRecognizerConfig(modelConfig=m))
 }
 private fun recognize(r:OfflineRecognizer,a:FloatArray,rate:Int):String {
  val s=r.createStream()
  try { s.acceptWaveform(a,rate); r.decode(s); return r.getResult(s).text } finally { s.release() }
 }
 private fun norm(s:String)=s.lowercase().filter { it.isLetterOrDigit() }
 private fun ts(v:Double):String { val n=(v*1000).toLong(); return String.format(Locale.US,"%02d:%02d:%02d,%03d",n/3600000,n/60000%60,n/1000%60,n%1000) }
 private fun clean(s:String)=s.replace(Regex("(^|[，。！？；、\\s])(?:嗯+|呃+|额+)(?=[，。！？；、\\s]|$)"),"$"+"1")
 private fun process(u:Uri){
  try {
   val p=recognizer(false); try { val w=recognizer(true); try {
    val raw=StringBuilder(); val edited=StringBuilder(); val srt=StringBuilder(); val check=StringBuilder(); var count=0; var seconds=0.0
    decode(u) { a,rate,total ->
     checkCancelled()
     val t=seconds; seconds+=a.size.toDouble()/rate
     val x=recognize(p,a,rate); checkCancelled(); val y=recognize(w,a,rate); val diff=norm(x)!=norm(y)
     if(x.isNotBlank()||y.isNotBlank()){
      count++; val line=if(x.isBlank())y else if(diff)x else clean(x).ifBlank{x}
      raw.appendLine(x); edited.appendLine(line); srt.appendLine(count).appendLine(ts(t)+" --> "+ts(seconds)).appendLine(line).appendLine()
      if(diff)check.appendLine(ts(t)).appendLine("主："+x).appendLine("核："+y).appendLine()
     }
     snapshot=Snapshot(true,"已处理 "+ts(seconds),if(total>0)(seconds/total*100).toInt().coerceIn(0,99) else 0,edited.toString().takeLast(12000))
     manager.notify(ID,notification(snapshot,true))
    }
    checkCancelled()
    val results=linkedMapOf("原始逐字稿.txt" to raw.toString(),"精简逐字稿.txt" to edited.toString(),"字幕.srt" to srt.toString(),"待核对.txt" to check.toString())
    snapshot=Snapshot(false,"完成，共 "+count+" 段",100,edited.toString(),results)
   }finally{w.release()}}finally{p.release()}
  }catch(e:Throwable){snapshot=snapshot.copy(running=false,status=if(cancelled)"已停止转录" else "识别失败："+e.toString())}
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
   var inputDone=false; var done=false; val info=MediaCodec.BufferInfo(); var chunk=FloatArray(rate*12); var pos=0; var encoding=2
   while(!done){
    checkCancelled()
    if(!inputDone){val idx=c.dequeueInputBuffer(10000); if(idx>=0){ val b=c.getInputBuffer(idx)!!; val n=ex.readSampleData(b,0); if(n<0){c.queueInputBuffer(idx,0,0,0,MediaCodec.BUFFER_FLAG_END_OF_STREAM);inputDone=true}else{c.queueInputBuffer(idx,0,n,ex.sampleTime,0);ex.advance()} }}
    val idx=c.dequeueOutputBuffer(info,10000)
    if(idx==MediaCodec.INFO_OUTPUT_FORMAT_CHANGED){val o=c.outputFormat; rate=o.getInteger(MediaFormat.KEY_SAMPLE_RATE);ch=o.getInteger(MediaFormat.KEY_CHANNEL_COUNT);encoding=if(o.containsKey(MediaFormat.KEY_PCM_ENCODING))o.getInteger(MediaFormat.KEY_PCM_ENCODING) else 2; require(encoding==2||encoding==4){"不支持的 PCM 格式"}; if(pos==0)chunk=FloatArray(rate*12)}
    if(idx>=0){val b=c.getOutputBuffer(idx)!!; b.position(info.offset);b.limit(info.offset+info.size);b.order(ByteOrder.LITTLE_ENDIAN);val bytes=if(encoding==4)4 else 2
     while(b.remaining()>=ch*bytes){var sum=0f;repeat(ch){sum+=if(encoding==4)b.float else b.short/32768f};chunk[pos++]=sum/ch;if(pos==chunk.size){consume(chunk,rate,total);chunk=FloatArray(rate*12);pos=0}}
     done=(info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM)!=0;c.releaseOutputBuffer(idx,false)
    }
   }
   if(pos>0)consume(chunk.copyOf(pos),rate,total)
  }finally{codec?.release();ex.release()}
 }
}
