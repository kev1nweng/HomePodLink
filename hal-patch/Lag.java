import android.media.*;
public class Lag { public static void main(String[] a) throws Exception {
  int s=Integer.parseInt(a[0]), amp=Integer.parseInt(a[1]);
  AudioTrack t=new AudioTrack.Builder().setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
   .setAudioFormat(new AudioFormat.Builder().setSampleRate(48000).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build()).setBufferSizeInBytes(19200*4).build();
  java.lang.reflect.Method lat=AudioTrack.class.getMethod("getLatency"); AudioTimestamp ts=new AudioTimestamp();
  t.play(); short[] b=new short[960]; long n=0;
  while(n<48000L*s){ for(int i=0;i<480;i++){short v=(short)(amp*Math.sin(2*Math.PI*440*(n+i)/48000)); b[2*i]=v;b[2*i+1]=v;} t.write(b,0,960); n+=480;
   if(n%48000==0){ boolean ok=t.getTimestamp(ts); long now=System.nanoTime(); double p=ts.framePosition+(now-ts.nanoTime)*48e-6; long h=t.getPlaybackHeadPosition()&0xffffffffL;
    System.out.printf("t=%ds ok=%b ts=%d age=%dms lag=%.0fms getLatency=%s buf=%d%n",n/48000,ok,ts.framePosition,(now-ts.nanoTime)/1000000,(h-p)/48,lat.invoke(t),t.getBufferSizeInFrames()); } }
  t.stop(); t.release(); System.out.flush(); System.exit(0); } }
