package com.vfetch.app;

import android.media.MediaExtractor;
import android.media.MediaCodec;
import android.media.MediaFormat;
import java.io.*;
import java.nio.*;

final class AndroidMedia {
    private static MediaFormat select(MediaExtractor src,String file,String type)throws IOException {
        src.setDataSource(file);
        for(int i=0;i<src.getTrackCount();i++) {
            MediaFormat f=src.getTrackFormat(i);
            if(f.getString("mime").startsWith(type+"/")) {
                src.selectTrack(i);
                return f;
            }
        }
        throw new IOException("Android could not read the "+type+" track.");
    }

    private static byte[] config(MediaFormat f,int index) {
        String key="csd-"+index;
        if(!f.containsKey(key)) return new byte[0];
        ByteBuffer buffer=f.getByteBuffer(key).duplicate();
        byte[] data=new byte[buffer.remaining()];
        buffer.get(data);
        return data;
    }

    static void merge(String picture,String sound,String path)throws IOException {
        MediaExtractor v=new MediaExtractor(), a=new MediaExtractor();
        try(RandomAccessFile target=new RandomAccessFile(path,"rw")) {
            MediaFormat vf=select(v,picture,"video"), af=select(a,sound,"audio");
            String mime=vf.getString("mime");
            boolean nal=mime.equals("video/avc") || mime.equals("video/hevc");
            byte[] video=Matroska.video(mime,vf.getInteger("width"),vf.getInteger("height"),config(vf,0),config(vf,1));
            byte[] audio=Matroska.audio(af.getString("mime"),af.getInteger("sample-rate"),
                af.getInteger("channel-count"),config(af,0),config(af,1));
            Matroska mux=new Matroska(target,video,audio,vf.containsKey("durationUs")?vf.getLong("durationUs")/1000:0);
            int capacity=vf.containsKey("max-input-size")?vf.getInteger("max-input-size"):0;
            ByteBuffer buffer=ByteBuffer.allocateDirect(Math.max(8<<20,Math.min(32<<20,capacity)));
            int nv=0,na=0;
            while(v.getSampleTrackIndex()>=0 || a.getSampleTrackIndex()>=0) {
                boolean isVideo=a.getSampleTrackIndex()<0 || v.getSampleTrackIndex()>=0 && v.getSampleTime()<=a.getSampleTime();
                MediaExtractor src=isVideo?v:a;
                buffer.clear();
                int count=src.readSampleData(buffer,0);
                if(count<0) throw new IOException("Incomplete media track.");
                byte[] sample=new byte[count];
                buffer.position(0);
                buffer.get(sample);
                mux.write(isVideo?1:2,Math.max(0,src.getSampleTime()/1000),!isVideo || (src.getSampleFlags()&1)!=0,
                          isVideo && nal ? Matroska.packet(sample) : sample);
                if(isVideo) nv++; else na++;
                src.advance();
            }
            if(nv==0 || na==0) throw new IOException("Empty media track.");
            mux.finish();
        } finally {
            v.release(); a.release();
        }
    }

    static void encode(String source,String target)throws IOException {
        MediaExtractor src=new MediaExtractor();
        MediaCodec codec=null;
        try(OutputStream out=new BufferedOutputStream(new FileOutputStream(target))) {
            MediaFormat format=select(src,source,"audio");
            codec=MediaCodec.createDecoderByType(format.getString("mime"));
            codec.configure(format,null,null,0);
            codec.start();
            MediaCodec.BufferInfo info=new MediaCodec.BufferInfo();
            Mp3Writer encoder=null;
            boolean eof=false;
            int rate=0, channels=0, idle=0;
            while(true) {
                if(!eof) {
                    int index=codec.dequeueInputBuffer(10000);
                    if(index>=0) {
                        ByteBuffer in=codec.getInputBuffer(index);
                        in.clear();
                        int size=src.readSampleData(in,0);
                        eof=size<0;
                        codec.queueInputBuffer(index,0,Math.max(0,size),eof?0:src.getSampleTime(),eof?4:0);
                        if(!eof) src.advance();
                        idle=0;
                    }
                }
                int index=codec.dequeueOutputBuffer(info,10000);
                if(index<0) {
                    if(++idle>1500) throw new IOException("Audio decoder timed out.");
                    continue;
                }
                idle=0;
                if(info.size>0 && (info.flags & 2)==0) {
                    if(encoder==null) {
                        MediaFormat decoded=codec.getOutputFormat();
                        channels=decoded.getInteger("channel-count");
                        rate=decoded.getInteger("sample-rate");
                        if(rate<=0 || channels<=0 || (decoded.containsKey("pcm-encoding") && decoded.getInteger("pcm-encoding")!=2))
                            throw new IOException("Unsupported PCM output.");
                        encoder=new Mp3Writer(out,rate);
                    }
                    ByteBuffer b=codec.getOutputBuffer(index).order(ByteOrder.LITTLE_ENDIAN);
                    int end=info.offset+info.size;
                    for(int pos=info.offset;pos+2*channels<=end;pos+=2*channels) {
                        short left=b.getShort(pos),right=channels>1?b.getShort(pos+2):left;
                        encoder.sample(left,right,rate);
                    }
                }
                codec.releaseOutputBuffer(index,false);
                if((info.flags & 4)!=0) break;
            }
            if(encoder==null) throw new IOException("The audio track was empty.");
            encoder.finish();
        } finally {
            if(codec!=null) codec.release();
            src.release();
        }
    }
}
