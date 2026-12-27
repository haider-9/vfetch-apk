package com.vfetch.app;

import java.io.*;
import java.nio.ByteBuffer;
import java.util.*;

/** Mux compressed Android extractor samples without re-encoding either stream. */
final class Matroska {
    private final RandomAccessFile file;
    private final long segment;
    private long cluster=-1, base;
    private final ByteArrayOutputStream cues=new ByteArrayOutputStream();

    private static byte[] number(long value) {
        int n=1;
        while(n<8 && value >>> (8*n)!=0) n++;
        byte[] data=new byte[n];
        while(n>0) {data[--n]=(byte)value;value>>>=8;}
        return data;
    }
    private static byte[] size(int length) {
        int n=1;
        while(length >= (1L<<(7*n))-1) n++;
        return number(length | (1L<<(7*n)));
    }
    private static byte[] join(byte[]... bytes) throws IOException {
        ByteArrayOutputStream out=new ByteArrayOutputStream();
        for(byte[] b:bytes) out.write(b);
        return out.toByteArray();
    }
    private static byte[] el(int id,byte[]... value) throws IOException {
        byte[] bytes=join(value);
        return join(number(id),size(bytes.length),bytes);
    }
    private static byte[] num(int id,long n)throws IOException {return el(id,number(n));}
    private static byte[] text(int id,String s)throws IOException {return el(id,s.getBytes("UTF-8"));}
    private static byte[] real(int id,double n)throws IOException {return el(id,ByteBuffer.allocate(8).putDouble(n).array());}
    private static byte[] track(int n,String codec,byte[] init,byte[] attributes)throws IOException {
        return el(0xae,num(0xd7,n),num(0x73c5,n),num(0x83,n),text(0x86,codec),
            init.length==0 ? new byte[0] : el(0x63a2,init),attributes);
    }
    static byte[] video(String mime,int width,int height,byte[] init,byte[] second)throws IOException {
        String id;
        switch(mime) {
            case "video/avc":
                id="V_MPEG4/ISO/AVC";
                if(init.length>0 && init[0]!=1) {
                    List<byte[]> nals=units(join(init,second));
                    byte[] sps=null, pps=null;
                    for(byte[] n:nals) {
                        if((n[0]&31)==7) sps=n;
                        if((n[0]&31)==8) pps=n;
                    }
                    if(sps==null||pps==null) throw new IOException("Missing H.264 headers");
                    init=join(new byte[]{1,sps[1],sps[2],sps[3],-1,(byte)225},length16(sps),new byte[]{1},length16(pps));
                }
                break;
            case "video/hevc":
                id="V_MPEGH/ISO/HEVC";
                if(init.length>0 && init[0]!=1) {
                    List<byte[]> sets=units(init);
                    byte[] head={1,1,0,0,0,0,0,0,0,0,0,0,120,-16,0,-4,-3,-8,-8,0,0,15,(byte)sets.size()};
                    ByteArrayOutputStream config=new ByteArrayOutputStream();
                    for(byte[] set:sets) {
                        int type=(set[0]>>1)&63;
                        if(type==33 && set.length>=15) {
                            int p=1;
                            for(int i=3;i<set.length && p<13;i++) {
                                if(set[i]==3 && set[i-1]==0 && set[i-2]==0) continue;
                                head[p++]=set[i];
                            }
                        }
                        config.write(128|type);config.write(0);config.write(1);config.write(length16(set));
                    }
                    init=join(head,config.toByteArray());
                }
                break;
            case "video/x-vnd.on2.vp9": id="V_VP9"; break;
            case "video/x-vnd.on2.vp8": id="V_VP8"; break;
            case "video/av01": id="V_AV1"; break;
            case "video/mp4v-es": id="V_MPEG4/ISO/ASP"; break;
            default: throw new IOException("Unsupported video track: "+mime);
        }
        return track(1,id,init,el(0xe0,num(0xb0,width),num(0xba,height)));
    }
    static byte[] audio(String mime,int rate,int channels,byte[] init,byte[] second)throws IOException {
        String id;
        switch(mime) {
            case "audio/mp4a-latm": id="A_AAC"; break;
            case "audio/opus": id="A_OPUS"; break;
            case "audio/mpeg": id="A_MPEG/L3"; break;
            case "audio/ac3": id="A_AC3"; break;
            case "audio/eac3": id="A_EAC3"; break;
            case "audio/flac": id="A_FLAC"; break;
            case "audio/vorbis":
                id="A_VORBIS";
                byte[] comment={3,118,111,114,98,105,115,0,0,0,0,0,0,0,0,1};
                init=join(new byte[]{2,(byte)init.length,(byte)comment.length},init,comment,second);
                break;
            default: throw new IOException("Unsupported audio track: "+mime);
        }
        byte[] extra=new byte[0];
        if(id.equals("A_OPUS") && init.length>=12) {
            long delay=((init[10]&255)|((init[11]&255)<<8))*1000000000L/48000;
            extra=join(num(0x56aa,delay),num(0x56bb,80000000));
        }
        return track(2,id,init,join(extra,el(0xe1,real(0xb5,rate),num(0x9f,channels))));
    }
    private static byte[] length16(byte[] nal)throws IOException {
        return join(new byte[]{(byte)(nal.length>>8),(byte)nal.length},nal);
    }
    private static List<byte[]> units(byte[] bytes) {
        List<byte[]> list=new ArrayList<>();
        int begin=0;
        for(int i=2;i<bytes.length;i++) {
            if(bytes[i]==1 && bytes[i-1]==0 && bytes[i-2]==0) {
                int end=i>=3 && bytes[i-3]==0?i-3:i-2;
                if(end>begin) list.add(Arrays.copyOfRange(bytes,begin,end));
                begin=i+1;
            }
        }
        if(begin<bytes.length) list.add(Arrays.copyOfRange(bytes,begin,bytes.length));
        return list;
    }
    static byte[] packet(byte[] bytes)throws IOException {
        if(bytes.length<4 || bytes[0]!=0 || bytes[1]!=0 ||
            (bytes[2]!=1 && (bytes[2]!=0||bytes[3]!=1))) return bytes;
        ByteArrayOutputStream result=new ByteArrayOutputStream();
        DataOutputStream d=new DataOutputStream(result);
        for(byte[] n:units(bytes)) {d.writeInt(n.length);d.write(n);}
        return result.toByteArray();
    }
    Matroska(RandomAccessFile out,byte[] video,byte[] audio,long ms)throws IOException {
        file=out;
        file.setLength(0);
        file.write(el(0x1a45dfa3,num(0x4286,1),num(0x42f7,1),num(0x42f2,4),num(0x42f3,8),
            text(0x4282,"matroska"),num(0x4287,4),num(0x4285,2)));
        file.writeInt(0x18538067);
        file.writeLong(0x01ffffffffffffffL);
        segment=file.getFilePointer();
        file.write(el(0x1549a966,num(0x2ad7b1,1000000),text(0x4d80,"VFetch"),text(0x5741,"VFetch"),
            ms>0?real(0x4489,ms):new byte[0]));
        file.write(el(0x1654ae6b,video,audio));
    }
    private void endCluster()throws IOException {
        if(cluster<0) return;
        long pos=file.getFilePointer();
        file.seek(cluster+4);
        file.writeLong(0x0100000000000000L | (pos-cluster-12));
        file.seek(pos);
    }
    void write(int track,long ms,boolean sync,byte[] data)throws IOException {
        if(cluster<0 || ms-base>30000 || ms-base < -30000 || track==1 && sync) {
            endCluster();
            base=ms;
            cluster=file.getFilePointer();
            file.writeInt(0x1f43b675); file.writeLong(0);
            file.write(num(0xe7,base));
            if(track==1 && sync) cues.write(el(0xbb,num(0xb3,ms),el(0xb7,num(0xf7,1),num(0xf1,cluster-segment))));
        }
        file.write(0xa3); file.write(size(data.length+4));
        file.write(0x80|track); file.writeShort((int)(ms-base)); file.write(sync?128:0); file.write(data);
    }
    void finish()throws IOException {
        endCluster();
        file.write(el(0x1c53bb6b,cues.toByteArray()));
    }
}
