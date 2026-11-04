// Written for pocketnix, not from upstream Termux: GPL-3.0-or-later.
package com.termux.view;

import android.graphics.Canvas;
import android.graphics.Paint;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalOutput;
import java.nio.charset.StandardCharsets;
import java.util.Random;
import org.junit.Test;

public class P5RenderFuzzTest {
    static class P extends Paint {
        @Override public float getFontSpacing(){return 20;} @Override public float ascent(){return -5;}
        @Override public float measureText(String t){return 10;} @Override public float measureText(CharSequence t,int s,int e){return 10;} @Override public float measureText(char[] t,int i,int c){return 10f*c;}
    }
    static final String E="\033";
    TerminalOutput out=new TerminalOutput(){ @Override public void write(byte[] d,int o,int c){} @Override public void titleChanged(String a,String b){} @Override public void onCopyTextToClipboard(String t){} @Override public void onPasteTextFromClipboard(){} @Override public void onBell(){} @Override public void onColorsChanged(){} };
    @Test public void renderingNeverThrows(){
        Random r=new Random(42);
        TerminalRenderer renderer=new TerminalRenderer(12,null,new P());
        Canvas canvas=new Canvas(){ @Override public void drawTextRun(char[] text,int index,int count,int cI,int cC,float x,float y,boolean rtl,Paint p){ if(index<0||count<0||index+count>text.length) throw new AssertionError("run out of bounds "+index+"+"+count+" of "+text.length);} };
        int[][] sizes={{1,1},{1,2},{2,1},{2,2},{3,2},{5,3},{20,5}};
        String[] pieces={"漢","́","a","😀","\r\n","\t","\b",E+"[1;3;4;9m",E+"[0m",E+"]8;;http://u"+E+"\\",E+"]8;;"+E+"\\",E+"[?1049h",E+"[?1049l",E+"[2J",E+"[K",E+"[3@",E+"[2P",E+"[L",E+"[M",E+"[?5h",E+"[?5l",E+"[?25l",E+"[?25h",E+"[7m",E+"[2 q",E+"[4 q",E+"#8",E+"[1;2r",E+"[r",E+"[?69h",E+"[1;2s",E+"[?69l",E+"[5;5H",E+"c",E+"[38;2;1;2;3m",E+"[48;5;9m", "‍","️","ำ","ᄀ","🇸"};
        for(int run=0;run<300;run++){
            int[] s=sizes[r.nextInt(sizes.length)];
            TerminalEmulator e=new TerminalEmulator(out,s[0],s[1],10,20,50,null);
            for(int i=0;i<200;i++){
                StringBuilder b=new StringBuilder(); for(int k=1+r.nextInt(6);k>0;k--) b.append(pieces[r.nextInt(pieces.length)]);
                byte[] x=b.toString().getBytes(StandardCharsets.UTF_8); 
                try { e.append(x,x.length);
                    if(r.nextInt(20)==0){ int[] t=sizes[r.nextInt(sizes.length)]; e.resize(t[0],t[1],10,20);} 
                    int hist=e.getScreen().getActiveTranscriptRows();
                    int top=hist==0?0:-r.nextInt(hist+1);
                    renderer.render(e,canvas,top,r.nextInt(3)-1,r.nextInt(3)-1,r.nextInt(3),r.nextInt(3));
                    e.getScreen().getTranscriptText(); e.getScreen().getHyperlinks(); e.getMainBuffer().getTranscriptText();
                    e.getScreen().getHyperlinkAt(r.nextInt(e.mColumns),top);
                } catch(Throwable t){ throw new AssertionError("at "+e.mColumns+"x"+e.mRows+" after "+b.toString().replace(E,"ESC"),t);}            
            }
        }
    }
}
