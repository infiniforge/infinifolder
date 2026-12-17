package com.infinifolder

import com.infinifolder.archive.*
import java.io.*

/** Generated archive fixtures only; exercises the packaged Android native reader under ART. */
object ArchiveRangeSmoke {
 @JvmStatic fun main(args:Array<String>) {
  val root=File(args[0]);val scratch=File(root,"scratch").apply {mkdirs()}
  val reader=ArchiveReader(scratch)
  var transferred=0L
  fun device(file:File):BlockDevice {
   val base=FileBlockDevice(RandomAccessFile(file,"r"),true)
   return object:BlockDevice by base {
    override fun readAt(offset:Long,buffer:ByteArray,dstOffset:Int,length:Int):Int =
     base.readAt(offset,buffer,dstOffset,length).also {transferred+=it.coerceAtLeast(0)}
   }
  }
  val archive=File(root,"large.rar")
  device(archive).use {range ->
   val tree=reader.buildTree(null,archive.name,{range.asInputStream()},device=range)
   check(tree.list("").map {it.name}.toSet()==setOf("disc.bin","disc.cue"))
   check(transferred<1024*1024) {"RAR catalog read payload: $transferred / ${archive.length()}"}
   val metadataBytes=transferred
   reader.openEntryStreaming(archive.name,"disc.cue",{range.asInputStream()},device=range).use {
    check(it.readBytes().contentEquals(File(root,"disc.cue").readBytes()))
   }
   check(transferred<2*1024*1024) {"Small CUE read consumed archive payload: $transferred"}
   reader.openEntryStreaming(archive.name,"disc.bin",{range.asInputStream()},device=range).use {
    val prefix=ByteArray(32);var at=0
    while(at<32){val n=it.read(prefix,at,32-at);check(n>0);at+=n}
    check(prefix.contentEquals(ByteArray(32){n->(n*17).toByte()}))
   }
   check(transferred<archive.length()/2) {"Prefix read downloaded complete RAR: $transferred"}
   check(scratch.listFiles().orEmpty().isEmpty()) {"Native reader staged an entire entry"}
   println("PASS RAR native metadata=$metadataBytes bytes, metadata/CUE/prefix total=$transferred of ${archive.length()}; no staged output")
  }
  val damaged=File(root,"damaged.rar")
  device(damaged).use {range ->
   val tree=reader.buildTree(null,damaged.name,{range.asInputStream()},device=range)
   check(tree.list("").isNotEmpty())
   val failure=runCatching {reader.openEntryStreaming(damaged.name,"disc.bin",{range.asInputStream()},device=range).use {it.copyTo(object:OutputStream(){override fun write(value:Int) {}
 override fun write(bytes:ByteArray,offset:Int,length:Int) {}})}}.exceptionOrNull()
   check(failure!=null && failure.toString().contains("verification")) {"Damaged member reached successful EOF: $failure"}
   println("PASS RAR CRC failure surfaces during selected-entry streaming")
  }
  val solid = File(root, "solid.7z")
  device(solid).use { range ->
   reader.openEntryStreaming(solid.name, "99-disc.ccd", { range.asInputStream() }, device = range).use { descriptor ->
    check(descriptor is ByteArrayInputStream) { "Solid metadata did not take the native read path" }
    check(descriptor.readBytes().contentEquals(File(root, "99-disc.ccd").readBytes()))
   }
  }
  device(solid).use { range ->
   reader.openEntryStreaming(solid.name, "00-disc.img", { range.asInputStream() }, device = range).use { data ->
    val prefix = ByteArray(32768)
    java.io.DataInputStream(data).readFully(prefix)
    check(prefix.contentEquals(ByteArray(prefix.size) { (it * 17).toByte() }))
   }
  }
  check(scratch.listFiles().orEmpty().isEmpty()) { "Solid metadata read staged archive content" }
  println("PASS native 7z read of a small descriptor after 16 MiB in the same solid block")
  println("COMPLETE")
 }
}
