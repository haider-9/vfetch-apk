package com.vfetch.app;

import java.io.IOException;
import java.io.OutputStream;

/** Streaming MPEG-1 Layer III, 320 kb/s stereo, long windows, no bit reservoir. */
final class Mp3Writer {
    private static final double[][] FILTER = new double[32][64], MDCT = new double[18][36];
    private static final double[] ALIAS = {-.6,-.535,-.33,-.185,-.095,-.041,-.0142,-.0037};
    private static final int[] LIN = {1,2,3,4,6,8,10,13};
    static {
        for (int b=0;b<32;b++) for (int k=0;k<64;k++)
            FILTER[b][k] = Math.cos((2*b+1)*(k-16)*Math.PI/64) / 32;
        for (int k=0;k<18;k++) for (int t=0;t<36;t++)
            MDCT[k][t] = Math.sin(Math.PI*(t+.5)/36)*Math.cos(Math.PI*(t+9.5)*(k+.5)/18)/9;
    }
    private final double[][] history = new double[2][512], pcm = new double[2][1152];
    private final double[][][] bands = new double[2][32][36];
    private final double[] y = new double[64], spectrum = new double[576], power = new double[576];
    private final int[] q = new int[576];
    private final OutputStream out;
    private final int rate, rateCode;
    private int samples, pad, phase;

    Mp3Writer(OutputStream out, int sampleRate) {
        this.out = out;
        rate = sampleRate == 44100 || sampleRate == 32000 ? sampleRate : 48000;
        rateCode = rate == 44100 ? 0 : rate == 48000 ? 1 : 2;
    }

    void sample(short left, short right, int inputRate) throws IOException {
        phase += rate;
        while (phase >= inputRate) {
            phase -= inputRate;
            push(left / 32768.0, right / 32768.0);
        }
    }

    private void push(double l, double r) throws IOException {
        pcm[0][samples] = l;
        pcm[1][samples++] = r;
        if (samples == 1152) {
            frame();
            samples = 0;
        }
    }

    void finish() throws IOException {
        for (int i=0;i<1104;i++) push(0,0);
        while (samples != 0) push(0,0);
        out.flush();
    }

    private void analyse(int ch, int start) {
        double[] h = history[ch];
        double[][] x = bands[ch];
        for (double[] band : x) System.arraycopy(band,18,band,0,18);
        for (int t=0;t<18;t++) {
            System.arraycopy(h,0,h,32,480);
            for (int i=0;i<32;i++) h[i] = pcm[ch][start+t*32+31-i];
            for (int k=0;k<64;k++) {
                double sum=0;
                for (int i=k;i<512;i+=64) sum += h[i]*MpegTables.D[i];
                y[k]=sum;
            }
            for (int b=0;b<32;b++) {
                double sum=0;
                for (int k=0;k<64;k++) sum += y[k]*FILTER[b][k];
                x[b][18+t] = (b&t&1)==0 ? sum : -sum;
            }
        }
        for (int b=0;b<32;b++) for (int k=0;k<18;k++) {
            double sum=0;
            for (int t=0;t<36;t++) sum += MDCT[k][t]*x[b][t];
            spectrum[18*b+k]=sum;
        }
        for (int b=18;b<576;b+=18) for (int i=0;i<8;i++) {
            double c=ALIAS[i], norm=1/Math.sqrt(1+c*c);
            double a=spectrum[b-1-i], d=spectrum[b+i];
            spectrum[b-1-i]=(a+d*c)*norm;
            spectrum[b+i]=(d-a*c)*norm;
        }
        for (int i=0;i<576;i++) power[i]=Math.pow(Math.abs(spectrum[i]),.75);
    }

    private int pairs, table;
    private int quantize(int gain) {
        double scale=Math.pow(2,(210-gain)*.1875);
        int max=0, last=-1;
        for (int i=0;i<576;i++) {
            int v=(int)(power[i]*scale+.4054);
            if (v>8206) return Integer.MAX_VALUE;
            q[i]=v;
            if (v>0) last=i;
            if (v>max) max=v;
        }
        pairs=(last+2)/2;
        table=0;
        while (max>14+(1<<LIN[table])) table++;
        int bits=0;
        for (int i=0;i<pairs*2;i+=2) {
            int a=q[i], b=q[i+1];
            bits+=MpegTables.BITS[16*Math.min(a,15)+Math.min(b,15)];
            if (a!=0) bits++;
            if (b!=0) bits++;
            if (a>=15) bits+=LIN[table];
            if (b>=15) bits+=LIN[table];
        }
        return bits;
    }

    private void frame() throws IOException {
        int length=144*320000/rate;
        pad+=144*320000%rate;
        int padding=pad>=rate ? 1 : 0;
        if (padding!=0) { pad-=rate; length++; }
        byte[] buffer=new byte[length];
        Bits side=new Bits(buffer,0), data=new Bits(buffer,36*8);
        side.put(0xfffbe000 | rateCode<<10 | padding<<9,32);
        side.put(0,20);
        for (int g=0;g<4;g++) {
            analyse(g%2,(g/2)*576);
            int budget=Math.min(4095,(length*8-data.pos)/(4-g));
            int low=0, high=255;
            while (low<high) {
                int mid=(low+high)/2;
                if (quantize(mid)>budget) low=mid+1;
                else high=mid;
            }
            int used=quantize(low);
            side.put(used,12); side.put(pairs,9); side.put(low,8);
            side.put(0,5);
            for (int r=0;r<3;r++) side.put(16+table,5);
            side.put(0,10);
            for (int i=0;i<2*pairs;i+=2) {
                int index=16*Math.min(q[i],15)+Math.min(q[i+1],15);
                data.put(MpegTables.CODE[index],MpegTables.BITS[index]);
                for (int j=i;j<i+2;j++) {
                    if (q[j]>=15) data.put(q[j]-15,LIN[table]);
                    if (q[j]!=0) data.put(spectrum[j]<0?1:0,1);
                }
            }
        }
        out.write(buffer);
    }

    private static final class Bits {
        final byte[] dst;
        int pos;
        Bits(byte[] b,int p) {dst=b; pos=p;}
        void put(int v,int n) {
            while (n-->0) {
                dst[pos>>3]|=((v>>>n)&1)<<(7-(pos&7));
                pos++;
            }
        }
    }
}
