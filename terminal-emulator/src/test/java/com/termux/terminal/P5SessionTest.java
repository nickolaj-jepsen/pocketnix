// Written for pocketnix, not from upstream Termux: GPL-3.0-or-later.
package com.termux.terminal;

import junit.framework.TestCase;
import java.util.concurrent.atomic.AtomicInteger;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

public class P5SessionTest extends TestCase {
    static class B implements TerminalBackend { TerminalBackend.Sink sink; public void start(int a,int b,int c,int d,Sink s){sink=s;} public void write(byte[] d,int o,int c){} public void resize(int a,int b,int c,int d){} public void close(){} }
    static class C implements TerminalSessionClient {
        int changes; String version;
        public void onTextChanged(TerminalSession s){changes++;} public void onTitleChanged(TerminalSession s){} public void onSessionFinished(TerminalSession s){}
        public void onCopyTextToClipboard(TerminalSession s,String t){} public void onBell(TerminalSession s){} public void onColorsChanged(TerminalSession s){}
        public void onTerminalCursorStateChange(boolean b){} public Integer getTerminalCursorStyle(){return null;}
        public void logError(String a,String b){} public void logWarn(String a,String b){} public void logInfo(String a,String b){} public void logDebug(String a,String b){} public void logVerbose(String a,String b){}
        public void logStackTraceWithMessage(String a,String b,Exception c){} public void logStackTrace(String a,Exception c){}
        @Override public String getTerminalVersionString(){return version;}
    }
    B b=new B(); C c=new C(); TerminalSession s;
    long now=1000;
    void init(){ s=new TerminalSession(b,100,c); s.updateSize(10,3,10,20); s.setClockForTest(()->now);}
    void feed(String t){ byte[] x=t.getBytes(StandardCharsets.UTF_8); b.sink.onOutput(x,0,x.length); s.drainOutput(); }
    static final String E="\033";
    public void testHold(){ init(); int c0=c.changes; feed(E+"[?2026ha"); assertEquals("no notification while held",c0,c.changes); assertEquals('a',s.getEmulator().getScreen().mLines[s.getEmulator().getScreen().externalToInternalRow(0)].mText[0]); feed(E+"[?2026l"); assertEquals("one notification at release",c0+1,c.changes); }
    public void testHoldRis(){ init(); feed(E+"[?2026ha"); int c0=c.changes; feed(E+"c"); assertEquals(c0+1,c.changes); feed("b"); assertEquals(c0+2,c.changes); }
    public void testHoldSplit(){ init(); int c0=c.changes; feed(E+"[?20"); int c1=c.changes; feed("26h"); feed("a"); assertEquals(c1+0,c.changes-0); feed(E+"[?2026l"); assertEquals(c1+1,c.changes); }
    public void testVersion(){ init(); c.version="pocketnix-1.2"; final java.io.ByteArrayOutputStream o=new java.io.ByteArrayOutputStream(); }
    public void testExitAfterOutput(){ init(); byte[] x="hi".getBytes(); b.sink.onOutput(x,0,2); b.sink.onExit(0,null); s.drainOutput(); assertFalse(s.isRunning()); assertTrue(s.getEmulator().getScreen().getTranscriptText().startsWith("hi")); }
    public void testHoldCarriesDeadlineAcrossReleaseAndReHold(){ init(); feed(E+"[?2026h"); now+=900; feed(E+"[?2026l"+E+"[?2026h"+"x"); now+=200; s.drainOutput(); assertTrue("a hold 200 ms old is still honoured", s.getEmulator().isSynchronizedOutput()); }
    public void testOneByOneSize(){ s=new TerminalSession(b,100,c); s.updateSize(1,1,1,1); feed("漢abc\r\n"); s.updateSize(0,0,1,1); s.updateSize(1,1,1,1); }
}
