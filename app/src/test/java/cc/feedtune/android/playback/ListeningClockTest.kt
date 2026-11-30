package cc.feedtune.android.playback

import org.junit.Assert.*
import org.junit.Test

class ListeningClockTest {
    @Test fun pauseBufferAndSeekTimeDoNotCount() {
        val c=ListeningClock()
        assertTrue(c.update("a",false,0,1000).isEmpty())
        c.update("a",true,1000,2000)
        c.update("a",true,3000,4000)
        val first=c.update("a",false,4000,5000).single()
        assertEquals(3000L,first.listenedMs)
        assertEquals(2000L,first.startedAt)
        assertTrue(c.update("a",false,14000,15000).isEmpty())
        c.update("a",true,14000,15000)
        assertEquals(1000L,c.update("a",false,15000,16000).single().listenedMs)
    }
    @Test fun logicalHandoffCountsOverlapOnce() {
        val c=ListeningClock()
        c.update("a",true,0,10000)
        c.update("a",true,4000,14000) // incoming starts physically, logical item still A
        val a=c.update("b",true,6000,16000).single()
        val b=c.update("b",false,10000,20000).single()
        assertEquals("a",a.id);assertEquals("b",b.id)
        assertEquals(10000L,a.listenedMs+b.listenedMs)
        assertEquals(16000L,b.startedAt)
    }
    @Test fun periodicFlushNeverRepeatsAndIgnoresWallClockJumps() {
        val c=ListeningClock()
        c.update("a",true,0,10000)
        val first=c.update("a",true,30000,-10000).single()
        assertEquals(30000L,first.listenedMs)
        assertTrue(c.update("a",true,30000,900000).isEmpty())
        assertEquals(5000L,c.update(null,false,35000,905000).single().listenedMs)
        assertTrue(c.update(null,false,40000,910000).isEmpty())
    }
    @Test fun repeatedPauseAndReorderedQueueDoNotCreatePhantomRecords() {
        val c=ListeningClock()
        c.update("a",true,0,1000)
        val record=c.update("a",false,2000,3000).single()
        assertEquals(2000L,record.listenedMs)
        assertTrue(c.update("a",false,3000,4000).isEmpty())
        assertTrue(c.update("b",false,4000,5000).isEmpty())
    }
}
