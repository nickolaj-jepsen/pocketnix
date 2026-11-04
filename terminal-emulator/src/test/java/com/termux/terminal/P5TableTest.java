// Written for pocketnix, not from upstream Termux: GPL-3.0-or-later.
package com.termux.terminal;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Random;

/** P5's independent run of terminal-vt.md's byte tables. Fails name the table row. */
public class P5TableTest extends TerminalTestCase {
    static final String ESC = "\033", BEL = "\007", ST = "\033\\";
    static final String PNG = Base64.getEncoder().encodeToString(new byte[]{(byte)0x89,'P','N','G',13,10,26,10,1,2,3,4,5,6,7,8});

    static class Placed { byte[] image; int col,row,w,h; boolean aspect; }
    List<Placed> placed = new ArrayList<>();
    int[] delta = {1,2};
    TerminalEmulator.ImagePlacer placer = (image,col,row,cw,ch,w,h,a) -> { Placed p=new Placed(); p.image=image;p.col=col;p.row=row;p.w=w;p.h=h;p.aspect=a; placed.add(p); return delta.clone(); };

    TerminalEmulator term(int c,int r){ withTerminalSized(c,r); mTerminal.setImagePlacerForTest(placer); placed.clear(); return mTerminal; }
    String out(){ return mOutput.getOutputAndClear(); }
    String txt(){ return mTerminal.getScreen().getTranscriptText(); }

    // DECSET 2026 (session half is in the session test below)
    public void testDecrqm(){ term(10,3); enterString(ESC+"[?2026$p"); assertEquals(ESC+"[?2026;2$y",out()); enterString(ESC+"[?2026h"+ESC+"[?2026$p"); assertEquals(ESC+"[?2026;1$y",out()); }
    public void testSyncRis(){ term(10,3); enterString(ESC+"[?2026ha"+ESC+"c"); assertFalse(mTerminal.isSynchronizedOutput()); }
    public void testSyncSplit(){ term(10,3); enterString(ESC+"[?2"); enterString("026"); enterString("h"); assertTrue(mTerminal.isSynchronizedOutput()); enterString("a"); assertEquals('a',mTerminal.getScreen().mLines[mTerminal.getScreen().externalToInternalRow(0)].mText[0]); }

    // XTVERSION with client-supplied identity: see testXtVersionHostSupplied in session test.
    public void testXtDefault(){ term(10,3); enterString(ESC+"[>q"); assertEquals(ESC+"P>|pocketnix"+ST,out()); enterString(ESC+"[>0q"); assertEquals(ESC+"P>|pocketnix"+ST,out()); enterString(ESC+"[>1q"); assertEquals("",out()); }

    // Sixel
    void sixel(String s){ term(80,24); mTerminal.resize(80,24,10,20); enterString(s+"x"); assertEquals("row: "+s.substring(0,Math.min(40,s.length())).replace(ESC,"ESC"),"x",txt().trim()); }
    public void testSixelA(){ sixel(ESC+"Pq#0;2;100;0;0#0~~~"+ST); }
    public void testSixelB(){ sixel(ESC+"P0;1;0q#0;2;100;0;0#0~~~"+ST); }
    public void testSixelC(){ sixel(ESC+"P0;1;0;q#0;2;100;0;0#0~~~"+ST); }
    public void testSixelD(){ sixel(ESC+"P1q#0;2;100;0;0#0~~~"+ST); sixel(ESC+"P1;2q#0;2;100;0;0#0~~~"+ST); }
    public void testSixel64k(){ StringBuilder b=new StringBuilder(ESC+"P0;1;0q#0;2;100;0;0#0"); while(b.length()<64*1024+64){ b.append("~~~~~~~~$~~~~~~~~-"); } sixel(b+ST); }
    public void testSixelOtherDcs(){ sixel(ESC+"Pzabc"+ST); }
    public void testSixel1MB(){ StringBuilder b=new StringBuilder(ESC+"P0;1;0q#0;2;100;0;0#0"); while(b.length()<1024*1024){ b.append("~~~~~~~~$~~~~~~~~-"); } sixel(b+ST); }
    public void testSixelRepeatBigAtBoundary(){ StringBuilder b=new StringBuilder(ESC+"Pq#0;2;100;0;0#0"); while(b.length()<300*1024){ b.append("!99999~"); } sixel(b+ST); }

    // Kitty
    public void testKittyPlain(){ term(80,24); delta=new int[]{1,2}; enterString(ESC+"_Ga=T,f=100,t=d;"+PNG+ST); assertEquals(1,placed.size()); assertEquals(0,placed.get(0).col); assertEquals(0,placed.get(0).w); assertEquals(0,placed.get(0).h); assertEquals("cursor as iTerm",2,mTerminal.getCursorCol()); assertEquals(0,mTerminal.getCursorRow()); }
    public void testKittyCR(){ term(80,24); enterString(ESC+"_Ga=T,f=100,t=d,c=2,r=1;"+PNG+ST); assertEquals(1,placed.size()); assertEquals(2*INITIAL_CELL_WIDTH_PIXELS,placed.get(0).w); assertEquals(INITIAL_CELL_HEIGHT_PIXELS,placed.get(0).h); assertFalse(placed.get(0).aspect); }
    public void testKittyChain(){ term(80,24); String a=PNG.substring(0,8), b=PNG.substring(8); enterString(ESC+"_Ga=T,f=100,t=d,c=2,r=1,m=1;"+a+ST); assertEquals("nothing till last",0,placed.size()); enterString(ESC+"_Gm=0;"+b+ST); assertEquals(1,placed.size()); assertEquals(2*INITIAL_CELL_WIDTH_PIXELS,placed.get(0).w); assertTrue(Arrays.equals(Base64.getDecoder().decode(PNG),placed.get(0).image)); }
    public void testKittyF24(){ term(80,24); enterString(ESC+"_Ga=T,f=24,t=d;AAAA"+ST+"x"); assertEquals(0,placed.size()); assertEquals("",out()); assertEquals("x",txt().trim()); }
    public void testKittyFile(){ term(80,24); enterString(ESC+"_Ga=T,f=100,t=f;L3RtcC9h"+ST+"x"); assertEquals(0,placed.size()); assertEquals("x",txt().trim()); }
    public void testKittyBadB64(){ term(80,24); enterString(ESC+"_Ga=T,f=100,t=d;!!!notbase64"+ST); assertEquals(0,placed.size()); assertEquals(0,mTerminal.getCursorCol()); assertEquals(0,mTerminal.getCursorRow()); }
    public void testKittyNotAnImageThroughTheRealPath(){ withTerminalSized(80,24); enterString(ESC+"_Ga=T,f=100,t=d;"+PNG+ST+"x"); assertEquals(1,mTerminal.getCursorCol()); assertEquals("x",txt().trim()); }
    public void testKittyOverBound(){ term(80,24); char[] big=new char[KittyGraphics.MAX_MESSAGE_CHARS+16]; Arrays.fill(big,'A'); enterString(ESC+"_Ga=T,f=100,t=d;"+new String(big)+ST+"x"); assertEquals(0,placed.size()); assertEquals("x",txt().trim()); }
    public void testApcOther(){ term(80,24); enterString(ESC+"_abc"+ST+"x"); assertEquals("x",txt().trim()); }
    public void testApcAfterBackToOsc(){ term(80,24); enterString(ESC+"_Ga=T,f=100,t=d;AAAA"+ST); char[] big=new char[150*1024]; Arrays.fill(big,'A'); enterString(ESC+"]52;c;"+new String(big)+BEL+"x"); assertEquals("x",txt().trim()); assertEquals("100KiB OSC52 limit holds after an APC", 0, mOutput.clipboardPuts.size()); }
    public void testKittyChainInterleavedText(){ term(80,24); enterString(ESC+"_Ga=T,f=100,m=1;"+PNG.substring(0,8)+ST+"hello"); enterString(ESC+"_Gm=0;"+PNG.substring(8)+ST); assertEquals(1,placed.size()); assertEquals("hello",txt().substring(0,5)); }

    // OSC 8
    String link(int c,int r){ return mTerminal.getScreen().getHyperlinkAt(c,r); }
    public void testOsc8a(){ term(10,3); enterString(ESC+"]8;;https://a.example"+ST+"link"+ESC+"]8;;"+ST); for(int i=0;i<4;i++) assertEquals("https://a.example",link(i,0)); assertNull(link(4,0));
        long s=mTerminal.getScreen().getStyleAt(0,0); assertTrue("underline regardless of SGR",(TextStyle.decodeEffect(s)&TextStyle.CHARACTER_ATTRIBUTE_HYPERLINK)!=0); }
    public void testOsc8b(){ term(10,3); enterString("a"+ESC+"]8;;U"+ST+"b"+ESC+"[0mc"+ESC+"]8;;"+ST+"d"); assertNull(link(0,0)); assertEquals("U",link(1,0)); assertEquals("U",link(2,0)); assertNull(link(3,0)); }
    public void testOsc8Reflow(){ term(10,3); enterString("abcd"+ESC+"]8;;U"+ST+"link"+ESC+"]8;;"+ST); mTerminal.resize(5,3,INITIAL_CELL_WIDTH_PIXELS,INITIAL_CELL_HEIGHT_PIXELS); assertLineIs(0,"abcdl"); assertLineIs(1,"ink  "); assertEquals("U",link(0,1)); List<TerminalBuffer.Hyperlink> l=mTerminal.getScreen().getHyperlinks(); assertEquals(1,l.size()); assertEquals(0,l.get(0).row); assertEquals(4,l.get(0).col); }
    public void testOsc8Last(){ term(5,3); enterString("ab"+ESC+"]8;;U"+ST+"cde"+ESC+"]8;;"+ST); assertEquals("U",link(4,0)); }
    public void testOsc8Clear(){ term(10,3); enterString(ESC+"]8;;U"+ST+"abc"+ESC+"]8;;"+ST+ESC+"[2J"); assertNull(link(0,0)); assertEquals(0,mTerminal.getScreen().getHyperlinks().size()); }
    public void testOsc8Ris(){ term(10,3); enterString(ESC+"]8;;U"+ST+ESC+"cb"); assertNull(link(0,0)); }
    public void testOsc8Hist(){ term(10,3); enterString(ESC+"]8;;U"+ST+"a"+ESC+"]8;;"+ST+"\r\n\r\n\r\n\r\n"); assertEquals("U",link(0,-2)); assertEquals(-2,mTerminal.getScreen().getHyperlinks().get(0).row); }
    public void testOsc8List(){ term(10,3); enterString(ESC+"]8;;a"+ST+"a"+ESC+"]8;;b"+ST+"b"+ESC+"]8;;c"+ST+"c"); List<TerminalBuffer.Hyperlink> l=mTerminal.getScreen().getHyperlinks(); assertEquals(3,l.size()); assertEquals("c",l.get(0).url); assertEquals("b",l.get(1).url); assertEquals("a",l.get(2).url); }
    public void testOsc8Wide(){ term(10,3); enterString(ESC+"]8;;U"+ST+"漢"+ESC+"]8;;"+ST); assertEquals("U",link(0,0)); assertEquals("U",link(1,0)); assertNull(link(2,0)); }
    public void testOsc8Combining(){ term(10,3); enterString(ESC+"]8;;U"+ST+"a"+ESC+"]8;;"+ST+"́"); assertEquals("U",link(0,0)); assertNull(link(1,0)); enterString("b́"); assertNull(link(1,0)); }
    public void testOsc8Alt(){ term(10,3); enterString(ESC+"]8;;U"+ST+"a"+ESC+"]8;;"+ST+ESC+"[?1049h"); assertEquals(0,mTerminal.getScreen().getHyperlinks().size()); assertNull(link(0,0)); assertEquals("U",mTerminal.getMainBuffer().getHyperlinkAt(0,0)); enterString(ESC+"[?1049l"); assertEquals("U",link(0,0)); }

    // Notifications, clipboard, colours: via a recording output
    static class Rec extends MockTerminalOutput { List<String> n=new ArrayList<>(); @Override public void onNotify(String t,String b){ n.add(t+"|"+b);} }
    Rec rec(int c,int r){ Rec x=new Rec(); mOutput=x; withTerminalSized(c,r); return x; }
    public void testN1(){ Rec r=rec(10,3); enterString(ESC+"]9;hello"+BEL); assertEquals(List.of("null|hello"),r.n); }
    public void testN2(){ Rec r=rec(10,3); enterString(ESC+"]9;4;1"+BEL); assertEquals(0,r.n.size()); }
    public void testN3(){ Rec r=rec(10,3); enterString(ESC+"]777;notify;T;B"+BEL); assertEquals(List.of("T|B"),r.n); }
    public void testN4(){ Rec r=rec(10,3); enterString(ESC+"]777;notify;T"+BEL); assertEquals(List.of("T|"),r.n); }
    public void testN5St(){ Rec r=rec(10,3); enterString(ESC+"]9;hello"+ST+ESC+"]777;notify;T;B;C"+ST); assertEquals(List.of("null|hello","T|B;C"),r.n); }
    public void testClipQ(){ Rec r=rec(10,3); enterString(ESC+"]52;c;?"+BEL); assertEquals(0,r.clipboardPuts.size()); assertEquals("",r.getOutputAndClear()); }
    public void testClipMime(){ Rec r=rec(10,3); String b=Base64.getMimeEncoder(4,new byte[]{13,10}).encodeToString("hello world".getBytes()); assertTrue(b.contains("\r")); enterString(ESC+"]52;c;"+b+BEL); assertEquals(List.of("hello world"),r.clipboardPuts); }
    public void testColors(){ term(10,3); enterString(ESC+"]104;300"+BEL+ESC+"]104;x"+BEL+ESC+"]104;-1"+BEL+ESC+"]104;1;;x;2000"+BEL+"z"); assertEquals("z",txt().trim()); }
    public void test1337Short(){ term(10,3); enterString(ESC+"]1337;ab"+BEL+"z"); assertEquals("z",txt().trim()); enterString(ESC+"]1337"+BEL+"y"); assertEquals("zy",txt().trim()); }
    public void testCellSize(){ term(80,24); enterString(ESC+"]1337;ReportCellSize"+BEL); assertEquals(ESC+"]1337;ReportCellSize="+INITIAL_CELL_HEIGHT_PIXELS+";"+INITIAL_CELL_WIDTH_PIXELS+BEL,out()); assertEquals(0,placed.size()); }

    // Cursor
    public void testCur1(){ term(10,3); enterString(ESC+"7"+ESC+"[?25l"+ESC+"8"); assertTrue(mTerminal.isCursorEnabled()); }
    public void testCur2(){ term(10,3); enterString(ESC+"[?25l"+ESC+"7"+ESC+"[?25h"+ESC+"8"); assertFalse(mTerminal.isCursorEnabled()); }
    public void testCur3(){ term(10,3); enterString(ESC+"[?1049h"+ESC+"[?25l"+ESC+"[?1049l"); assertTrue(mTerminal.isCursorEnabled()); }
    public void testCur4Blink(){ term(10,3); mTerminal.setCursorBlinkingEnabled(true); mTerminal.setCursorBlinkState(false); assertFalse(mTerminal.shouldCursorBeVisible()); enterString(ESC+"c"); assertTrue(mTerminal.shouldCursorBeVisible()); mTerminal.setCursorBlinkState(true); enterString(ESC+"c"); assertTrue(mTerminal.shouldCursorBeVisible()); }
    public void testUnpairedDecrc(){ term(10,3); enterString(ESC+"8"); assertTrue("ESC 8 with no ESC 7",mTerminal.isCursorEnabled()); enterString(ESC+"[?1049l"); assertTrue(mTerminal.isCursorEnabled()); }

    // Robustness
    public void testWideOne(){ term(1,1); enterString("漢x"); term(3,3); enterString(ESC+"[?69h"+ESC+"[3;3s"+ESC+"[1;3H漢"); }
    public void testReuse(){ term(3,3); enterString("aaaa\r\nb\r\nc\r\nd\r\ne"); assertEquals("c\nd\ne",txt().trim().substring(txt().trim().indexOf('c'))); }
    public void testCtorSmall(){ for(int c=1;c<4;c++) for(int r=1;r<4;r++){ term(c,r); enterString("abc\r\n漢"+ESC+"[2J"); mTerminal.resize(1,1,1,1); mTerminal.resize(0,0,1,1); mTerminal.resize(c,r,1,1);} }

    static final String[] CSI_FINALS="@ABCDEFGHIJKLMPSTXZ`abcdefghilmnpqrstuvwxz{|}~".split("");
    static final String[] PRE={"","?",">","!","<","=","$","'"," ","*","\"","#","%"};
    public void testMyFuzz(){
        Random rnd=new Random(0x5ca1ab1e);
        int[][] sizes={{1,1},{1,2},{2,1},{2,2},{3,1},{80,1},{1,80},{5,3},{80,24}};
        for(int i=0;i<60000;i++){
            int[] s=sizes[rnd.nextInt(sizes.length)];
            if(i%50==0) term(s[0],s[1]);
            StringBuilder b=new StringBuilder();
            int n=1+rnd.nextInt(4);
            for(int k=0;k<n;k++){
                switch(rnd.nextInt(12)){
                    case 0: b.append(ESC).append("[").append(PRE[rnd.nextInt(PRE.length)]); args(b,rnd); b.append(PRE[rnd.nextInt(PRE.length)]); b.append(CSI_FINALS[rnd.nextInt(CSI_FINALS.length)]); break;
                    case 1: b.append(ESC).append("[?"); args(b,rnd); b.append(rnd.nextBoolean()?"h":"l"); break;
                    case 2: b.append(ESC).append("]").append(new int[]{0,2,4,8,9,10,11,12,52,104,110,111,112,119,777,1337,5,6,99999999}[rnd.nextInt(19)]).append(";"); str(b,rnd); b.append(rnd.nextBoolean()?BEL:rnd.nextBoolean()?ST:""); break;
                    case 3: b.append(ESC).append("P"); args(b,rnd); b.append("q"); for(int j=rnd.nextInt(40);j>0;j--) b.append("#!\"$-~?0123456789;".charAt(rnd.nextInt(18))); b.append(rnd.nextBoolean()?ST:""); break;
                    case 4: b.append(ESC).append("_G"); for(int j=rnd.nextInt(5);j>0;j--){ b.append("aftcrqimIsvXYxyzp".charAt(rnd.nextInt(17))).append("="); b.append(rnd.nextBoolean()?""+rnd.nextInt():"Ttdqp".charAt(rnd.nextInt(5))); b.append(","); } b.append(";"); if(rnd.nextBoolean()) b.append(PNG); b.append(rnd.nextBoolean()?ST:""); break;
                    case 5: b.append(ESC).append("=>#()*+78cDEHMNOZ\\^_]P[".charAt(rnd.nextInt(23))); break;
                    case 6: b.append("漢́a😀\r\n\t\b".charAt(rnd.nextInt(8))); break;
                    case 7: b.append(ESC).append("[?1049").append(rnd.nextBoolean()?"h":"l"); break;
                    case 8: b.append(ESC).append("[").append(rnd.nextInt()).append(";").append(rnd.nextInt()).append("r"); break;
                    case 9: b.append(ESC).append("[?69h").append(ESC).append("[").append(rnd.nextInt(5)).append(";").append(rnd.nextInt(5)).append("s"); break;
                    case 10: b.append("漢漢漢"); break;
                    default: b.append((char)rnd.nextInt(128)); break;
                }
            }
            if(rnd.nextInt(30)==0){ int[] t=sizes[rnd.nextInt(sizes.length)]; mTerminal.resize(t[0],t[1],1+rnd.nextInt(30),1+rnd.nextInt(30)); }
            try { byte[] bytes=b.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8); mTerminal.append(bytes,bytes.length); }
            catch(Throwable t){ throw new AssertionError("input["+i+"] at "+mTerminal.mColumns+"x"+mTerminal.mRows+": "+b.toString().replace(ESC,"ESC").replace(BEL,"BEL"),t); }
        }
    }
    static void args(StringBuilder b,Random r){ for(int j=r.nextInt(5);j>0;j--){ b.append(new int[]{0,1,2,5,25,38,48,1049,2026,65535,70000,Integer.MAX_VALUE,-1}[r.nextInt(13)]); if(r.nextBoolean())b.append(";"); } }
    static void str(StringBuilder b,Random r){ for(int j=r.nextInt(12);j>0;j--) b.append("0123456789;:?abc=/,#rgb".charAt(r.nextInt(23))); }
}
