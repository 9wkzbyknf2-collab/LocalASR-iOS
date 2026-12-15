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

class MainActivity: Activity() {
 private lateinit var status: TextView
 private lateinit var output: TextView
 private lateinit var start: Button
 private lateinit var pick: Button
 private lateinit var save: Button
 private lateinit var progress: ProgressBar
 private var uri: Uri? = null
 private var results = linkedMapOf<String,String>()
 private var pending = ""
 override fun onCreate(state: Bundle?) {
  super.onCreate(state)
  val root=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(32,32,32,32) }
  root.addView(TextView(this).apply { text="LocalASR · 本地双模型转录"; textSize=24f })
  pick=Button(this).apply { text="导入录音或视频"; setOnClickListener { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply { type="*/*"; addCategory(Intent.CATEGORY_OPENABLE); putExtra(Intent.EXTRA_MIME_TYPES,arrayOf("audio/*","video/*")) },1) } }; root.addView(pick)
  start=Button(this).apply { text="开始离线转录"; isEnabled=false; setOnClickListener { transcribe() } }; root.addView(start)
  progress=ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal).apply { max=100 }; root.addView(progress)
  status=TextView(this).apply { text="Paraformer 主识别 + Whisper 核对；请保持前台。"; textSize=16f }; root.addView(status)
  save=Button(this).apply { text="导出 TXT / SRT / 核对报告"; isEnabled=false; setOnClickListener { val names=results.keys.toTypedArray(); android.app.AlertDialog.Builder(this@MainActivity).setItems(names){_,i-> pending=names[i]; startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply { type="text/plain"; addCategory(Intent.CATEGORY_OPENABLE); putExtra(Intent.EXTRA_TITLE,pending) },2) }.show() } }; root.addView(save)
  output=TextView(this).apply { textSize=16f; setTextIsSelectable(true) }
  root.addView(ScrollView(this).apply { addView(output) },LinearLayout.LayoutParams(-1,0,1f))
  setContentView(root)
 }
 override fun onActivityResult(req:Int,res:Int,data:Intent?) {
  super.onActivityResult(req,res,data)
  if(res!=RESULT_OK)return
  val u=data?.data?:return
  if(req==1){ uri=u; status.text="已选择文件"; start.isEnabled=true; save.isEnabled=false; output.text="" }
  if(req==2){ try { contentResolver.openOutputStream(u)?.use { it.write(results[pending]!!.toByteArray(Charsets.UTF_8)) }; status.text="已导出 "+pending } catch(e:Exception){status.text=e.toString()} }
 }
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
 private fun transcribe(){
  val u=uri?:return; start.isEnabled=false; pick.isEnabled=false; save.isEnabled=false; progress.progress=0; output.text=""; status.text="加载离线模型…"
  Thread {
   try {
    val p=recognizer(false); try { val w=recognizer(true); try {
    val raw=StringBuilder(); val edited=StringBuilder(); val srt=StringBuilder(); val check=StringBuilder(); var count=0; var seconds=0.0
    decode(u) { a,rate,total ->
     val t=seconds; seconds+=a.size.toDouble()/rate
     val x=recognize(p,a,rate); val y=recognize(w,a,rate); val diff=norm(x)!=norm(y)
     if(x.isNotBlank()||y.isNotBlank()){
      count++; val line=if(x.isBlank())y else if(diff)x else clean(x).ifBlank{x}
      raw.appendLine(x); edited.appendLine(line); srt.appendLine(count).appendLine(ts(t)+" --> "+ts(seconds)).appendLine(line).appendLine()
      if(diff)check.appendLine(ts(t)).appendLine("主："+x).appendLine("核："+y).appendLine()
     }
     runOnUiThread { progress.progress=if(total>0)(seconds/total*100).toInt().coerceIn(0,100) else 0; status.text="已处理 "+ts(seconds); output.text=edited.toString().takeLast(12000) }
    }
    results=linkedMapOf("原始逐字稿.txt" to raw.toString(),"精简逐字稿.txt" to edited.toString(),"字幕.srt" to srt.toString(),"待核对.txt" to check.toString())
    runOnUiThread { status.text="完成，共 "+count+" 段"; progress.progress=100; save.isEnabled=true; output.text=edited.toString() }
    } finally { w.release() } } finally { p.release() }
   } catch(e:Throwable){runOnUiThread{status.text="识别失败："+e.toString()}}
   finally {runOnUiThread{start.isEnabled=true;pick.isEnabled=true}}
  }.start()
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
