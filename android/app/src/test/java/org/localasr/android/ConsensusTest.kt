package org.localasr.android
import org.junit.Test
import org.junit.Assert.*
class ConsensusTest {
 @Test fun threeOfFive(){val v=Consensus.vote(listOf("滚珠丝杠","滚柱丝杠","滚柱丝杠","滚珠丝杠","滚柱丝杠"));assertEquals("滚柱丝杠",v.text);assertTrue(v.uncertain)}
 @Test fun agreement(){val v=Consensus.vote(List(5){"机器人"});assertEquals("机器人",v.text);assertFalse(v.uncertain)}
 @Test fun silence(){assertEquals("",Consensus.vote(List(5){""}).text)}
 @Test fun differentSpans(){val v=Consensus.vote(listOf("甲乙丙","甲乙丁","甲己丙","甲乙丙","戊乙丙"));assertEquals("甲乙丙",v.text)}
 @Test fun noInventedMajority(){val v=Consensus.vote(listOf("甲","乙","丙","丁","戊"));assertTrue(v.uncertain);assertTrue(v.text in listOf("甲","乙","丙","丁","戊"))}
}
