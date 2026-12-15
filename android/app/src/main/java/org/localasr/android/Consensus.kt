package org.localasr.android

/** Strict 3-of-5 character voting on an edit-distance alignment; disagreements remain in a report. */
object Consensus {
 data class Vote(val text:String,val uncertain:Boolean)
 private fun norm(input:String)=input.lowercase().filter{it.isLetterOrDigit()}
 private fun distance(a:String,b:String):Int {
  var prev=IntArray(b.length+1){it}
  for(i in a.indices){val row=IntArray(b.length+1);row[0]=i+1;for(j in b.indices)row[j+1]=minOf(row[j]+1,prev[j+1]+1,prev[j]+if(a[i]==b[j])0 else 1);prev=row}
  return prev[b.length]
 }
 private data class Aligned(val chars:Array<String>,val ins:Array<String>)
 private fun align(a:String,b:String):Aligned {
  val m=a.length;val n=b.length;val d=Array(m+1){IntArray(n+1)}
  for(i in 0..m)d[i][0]=i;for(j in 0..n)d[0][j]=j
  for(i in 1..m)for(j in 1..n)d[i][j]=minOf(d[i-1][j]+1,d[i][j-1]+1,d[i-1][j-1]+if(a[i-1]==b[j-1])0 else 1)
  val chars=Array(m){""};val ins=Array(m+1){""};var i=m;var j=n
  while(i>0||j>0){
   if(i>0&&j>0&&d[i][j]==d[i-1][j-1]+(if(a[i-1]==b[j-1])0 else 1)){chars[i-1]=b[j-1].toString();i--;j--}
   else if(i>0&&d[i][j]==d[i-1][j]+1){i--}
   else{ins[i]=b[j-1]+ins[i];j--}
  }
  return Aligned(chars,ins)
 }
 fun vote(raw:List<String>):Vote {
  require(raw.size==5)
  val v=raw.map{norm(it)}
  val majority=v.groupingBy{it}.eachCount().maxByOrNull{it.value}!!
  if(majority.value>=3)return Vote(raw.first{norm(it)==majority.key},v.distinct().size>1)
  if(v.all{it.isBlank()})return Vote("",false)
  if(v.any{it.length>1200})return Vote(raw.first{it.isNotBlank()},true)
  // A blank anchor is unsafe for disputed audio; preserve a non-empty candidate.
  val anchor=v.indices.filter{v[it].isNotBlank()}.minByOrNull{i->v.sumOf{distance(v[i],it)}}!!
  val a=v[anchor]
  // bound edit-distance memory for unusually repetitive/hallucinated outputs.
  val aligned=v.map{align(a,it)}
  fun elect(values:List<String>,fallback:String):String {
   val winner=values.groupingBy{it}.eachCount().maxByOrNull{it.value}!!
   return if(winner.value>=3)winner.key else fallback
  }
  val combined=buildString{
   for(i in 0..a.length){append(elect(aligned.map{it.ins[i]},""));if(i<a.length)append(elect(aligned.map{it.chars[i]},a[i].toString()))}
  }
  return Vote(raw.firstOrNull{norm(it)==combined}?:combined,true)
 }
}
