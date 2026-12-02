package com.skammessenger.history
import org.junit.Assert.*
import org.junit.Test
class NativeGroupRosterRefreshScheduleTest {
 private fun read(s:NativeGroupRosterRefreshSchedule,active:List<Long>,at:Long):List<Long> =
  s.take(active,at).also { batch -> batch.forEach(s::complete) }
 @Test fun firstReadTransportAbortKeepsCurrentAndUnprocessedBatchForRetry() {
  val s=NativeGroupRosterRefreshSchedule(120000);s.request();val groups=(1L..15L).toList()
  val batch=s.take(groups,1);assertEquals((1L..10L).toList(),batch)
  // The original classification throws before any completion, exactly as a failed transport.
  assertTrue(s.pending);assertEquals(batch,s.take(groups,2))
  batch.take(3).forEach(s::complete)
  assertEquals((4L..13L).toList(),s.take(groups,3))
  read(s,groups,4);read(s,groups,5);assertFalse(s.pending)
 }

 @Test fun rosterHintBypassesRecentDeparturePacing() {
  val s=NativeGroupRosterRefreshSchedule(120000)
  assertEquals(listOf(1L),read(s,listOf(1L),120000));assertTrue(read(s,listOf(1L),120001).isEmpty())
  s.request();assertTrue(s.pending);assertEquals(listOf(1L),read(s,listOf(1L),120002));assertFalse(s.pending)
 }
 @Test fun repeatedHintsCannotStarveLaterGroupsOrExceedBudget() {
  val s=NativeGroupRosterRefreshSchedule(120000);val groups=(1L..25L).toList()
  s.request();assertEquals((1L..10L).toList(),read(s,groups,1))
  repeat(1000){s.request()};assertEquals((11L..20L).toList(),read(s,groups,2))
  s.request();assertEquals((21L..25L).toList()+(1L..5L).toList(),read(s,groups,3))
 }
 @Test fun closedRemovedUnknownGroupsCannotBeReadFromHints() {
  val s=NativeGroupRosterRefreshSchedule(120000,1);s.request();assertEquals(listOf(1L),read(s,listOf(1L,2L),1))
  s.request();assertEquals(listOf(3L),read(s,listOf(3L),2));assertFalse(s.pending)
  s.request();assertTrue(read(s,emptyList(),3).isEmpty());assertFalse(s.pending)
 }
 @Test fun transientReadFailureKeepsContinuationButDoesNotStarveOthers() {
  val s=NativeGroupRosterRefreshSchedule(120000,1);s.request();assertEquals(listOf(1L),read(s,listOf(1L,2L),1))
  s.retry(1L);assertTrue(s.pending);assertEquals(listOf(2L),read(s,listOf(1L,2L),2))
  assertEquals(listOf(1L),read(s,listOf(1L,2L),3));assertFalse(s.pending)
 }
 @Test fun hintDuringAdmittedReadRemainsPending() {
  val s=NativeGroupRosterRefreshSchedule(120000);s.request();read(s,listOf(1L),1)
  s.request();assertTrue(s.pending);assertEquals(listOf(1L),read(s,listOf(1L),2));assertFalse(s.pending)
 }
 @Test fun duplicateHintsCoalesceAndOrdinaryReadsKeepPacing() {
  val s=NativeGroupRosterRefreshSchedule(120000);repeat(1000){s.request()}
  assertEquals(listOf(1L),read(s,listOf(1L),1));assertFalse(s.pending)
  assertTrue(read(s,listOf(1L),120000).isEmpty());assertEquals(listOf(1L),read(s,listOf(1L),120001))
 }
}
