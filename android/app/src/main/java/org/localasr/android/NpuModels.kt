package org.localasr.android

import android.content.Context
import android.os.Build
import android.os.StatFs
import com.k2fsa.sherpa.onnx.*
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.*
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

data class NpuPack(val id:String,val name:String,val tag:String,val archive:String,val sha:String,val size:Long,val names:List<String>)
object NpuModels {
 private const val ROOT="https://github.com/k2-fsa/sherpa-onnx/releases/download/"
 val packs=listOf(
  NpuPack("paraformer","Paraformer","asr-models-qnn-binary","sherpa-onnx-qnn-SM8850-binary-10-seconds-paraformer-zh-2023-03-28-int8.tar.bz2","589e30af117782e6d60cef40a813fc0255c5a6bdd150e160f2ac9390f4241dd7",151647265,listOf("encoder.bin","predictor.bin","decoder.bin","tokens.txt")),
  NpuPack("sensevoice","SenseVoice","asr-models-qnn-binary","sherpa-onnx-qnn-SM8850-binary-10-seconds-sense-voice-zh-en-ja-ko-yue-2024-07-17-int8.tar.bz2","ecbc1ffba39f8e23582b79a199d12e8455425a22ef7b6b18c535ce25fcff2d64",162023574,listOf("model.bin","tokens.txt")),
  NpuPack("zipformer","Zipformer CTC","asr-models-qnn-binary","sherpa-onnx-qnn-SM8850-binary-10-seconds-zipformer-ctc-zh-2025-12-22-int8.tar.bz2","76eb33b18ac7cd2496993420cabad6ee81ff9b8bfc554ae6c341d4413674580d",268094955,listOf("model.bin","tokens.txt")),
  NpuPack("whisper","Whisper Small","asr-models-qnn-binary-2","sherpa-onnx-qnn-SM8850-binary-whisper-small.tar.bz2","515fc9d8815d42ba48891037d8daabcf7de5ae266ae1e0c012299a0aa5d998d3",507154196,listOf("encoder.bin","decoder.bin","tokens.txt")),
  NpuPack("xasr","X-ASR","asr-models-qnn-binary","sherpa-onnx-qnn-SM8850-binary-x-asr-streaming-zipformer-transducer-zh-en-punct-2026-06-05-chunk-size-480ms.tar.bz2","24c2766974687a2331986573a6238d957a597822e49d3c497fe256262e0191c0",277375822,listOf("encoder.bin","decoder.bin","joiner.bin","tokens.txt"))
 )
 fun supported():Boolean = Build.VERSION.SDK_INT>=31 && Build.SOC_MODEL.contains("8850",true)
 fun device()=Build.MODEL+" / "+(if(Build.VERSION.SDK_INT>=31)Build.SOC_MODEL else "未知芯片")
 private fun root(c:Context)=File(c.filesDir,"sm8850-qnn-240").apply{mkdirs()}
 private fun dir(c:Context,p:NpuPack)=File(root(c),p.id)
 fun installed(c:Context,p:NpuPack):Boolean {
  val d=dir(c,p)
  return File(d,"verified.sha256").run{isFile&&readText()==p.sha}&&p.names.all{File(d,it).run{isFile&&length()>0}}
 }
 fun allReady(c:Context)=packs.all{installed(c,it)}
 fun prepare(c:Context,check:()->Unit,progress:(String,Int)->Unit) {
  require(supported()){"仅支持 SM8850：${device()}"} 
  val total=packs.sumOf{it.size};var done=0L
  if(!allReady(c))require(StatFs(root(c).absolutePath).availableBytes>3_000_000_000L){"请保留至少 3GB 可用存储后再安装模型"}
  for(p in packs){
   check()
   if(!installed(c,p)){
    val base=root(c);val part=File(base,p.id+".tar.bz2.part");val tmp=File(base,p.id+".extract")
    // Each archive is obtained from the official release and checked against GitHub asset SHA-256.
    val md=MessageDigest.getInstance("SHA-256")
    val con=URL(ROOT+p.tag+"/"+p.archive).openConnection() as HttpURLConnection
    con.instanceFollowRedirects=true;con.connectTimeout=30000;con.readTimeout=30000
    try{
     require(con.responseCode==200){"模型下载失败 HTTP "+con.responseCode}
     con.inputStream.buffered().use{i->part.outputStream().buffered().use{o->
      val buf=ByteArray(256*1024);var nbytes=0L;var last=0L
      while(true){check();val n=i.read(buf);if(n<0)break;o.write(buf,0,n);md.update(buf,0,n);nbytes+=n;require(nbytes<=p.size){"模型大小不匹配"};if(nbytes-last>1_000_000){last=nbytes;progress("下载 "+p.name+" "+(nbytes*100/p.size)+"%",((done+nbytes)*100/total).toInt().coerceIn(0,99))}}
      require(nbytes==p.size){"下载不完整"}
     }}
    }finally{con.disconnect()}
    val sha=md.digest().joinToString(""){"%02x".format(it.toInt() and 255)}
    require(sha==p.sha){"模型校验失败："+p.name}
    tmp.deleteRecursively();tmp.mkdirs()
    progress("解压并验证 "+p.name,(done*100/total).toInt())
    val seen=mutableSetOf<String>()
    TarArchiveInputStream(BZip2CompressorInputStream(part.inputStream().buffered())).use{tar->
     while(true){
      check();val e=tar.nextTarEntry?:break
      val name=e.name.substringAfterLast('/')
      if(e.isFile&&name in p.names){require(seen.add(name)){"重复文件"};require(e.size in 1..2_000_000_000L){"不支持的模型长度"}
       File(tmp,name).outputStream().buffered().use{o->val buf=ByteArray(256*1024);while(true){check();val n=tar.read(buf);if(n<0)break;o.write(buf,0,n)}}
      }
     }
    }
    require(seen.containsAll(p.names)){"模型包缺少文件："+p.name}
    File(tmp,"verified.sha256").writeText(p.sha)
    val d=dir(c,p);d.deleteRecursively();require(tmp.renameTo(d)){"无法安装模型"}
    part.delete()
   }
   done+=p.size;progress(p.name+" 已就绪",(done*100/total).toInt())
  }
 }
 interface Engine:Closeable {fun recognize(a:FloatArray,rate:Int):String}
 fun engine(c:Context,p:NpuPack):Engine{
  require(supported()){"芯片不匹配：${device()}"};require(installed(c,p)){"尚未安装 "+p.name}
  val native=c.applicationInfo.nativeLibraryDir
  OfflineRecognizer.prependAdspLibraryPath(native)
  val d=dir(c,p)
  fun qc(vararg bins:String)=QnnConfig(backendLib="libQnnHtp.so",systemLib="libQnnSystem.so",contextBinary=bins.joinToString(","){File(d,it).absolutePath})
  val tokens=File(d,"tokens.txt").absolutePath
  if(p.id=="xasr"){
   val r=OnlineRecognizer(config=OnlineRecognizerConfig(modelConfig=OnlineModelConfig(transducer=OnlineTransducerModelConfig(qnnConfig=qc("encoder.bin","decoder.bin","joiner.bin")),tokens=tokens,provider="qnn",modelType="zipformer",numThreads=1),enableEndpoint=false))
   return object:Engine{
    override fun recognize(a:FloatArray,rate:Int):String{
     val s=r.createStream();try{s.acceptWaveform(a,rate);s.acceptWaveform(FloatArray(rate),rate);s.inputFinished();var n=0;while(r.isReady(s)){r.decode(s);require(++n<10000){"X-ASR 解码超出预期"}};return r.getResult(s).text}finally{s.release()}
    }
    override fun close()=r.release()
   }
  }
  val m=when(p.id){
   "paraformer"->OfflineModelConfig(paraformer=OfflineParaformerModelConfig(qnnConfig=qc("encoder.bin","predictor.bin","decoder.bin")),tokens=tokens,provider="qnn",numThreads=1)
   "sensevoice"->OfflineModelConfig(senseVoice=OfflineSenseVoiceModelConfig(language="auto",useInverseTextNormalization=false,qnnConfig=qc("model.bin")),tokens=tokens,provider="qnn",numThreads=1)
   "zipformer"->OfflineModelConfig(zipformerCtc=OfflineZipformerCtcModelConfig(qnnConfig=qc("model.bin")),tokens=tokens,provider="qnn",numThreads=1)
   "whisper"->OfflineModelConfig(whisper=OfflineWhisperModelConfig(language="zh",task="transcribe",qnnConfig=qc("encoder.bin","decoder.bin")),tokens=tokens,provider="qnn",numThreads=1)
   else->error("未知模型")
  }
  val r=OfflineRecognizer(config=OfflineRecognizerConfig(modelConfig=m))
  return object:Engine{
   override fun recognize(a:FloatArray,rate:Int):String{val s=r.createStream();try{s.acceptWaveform(a,rate);r.decode(s);return r.getResult(s).text}finally{s.release()}}
   override fun close()=r.release()
  }
 }
}
