package app.valorance.islandbridge;

import android.graphics.*;
import android.graphics.drawable.Icon;
import android.os.SystemClock;

// Samples belong to the listener's main thread. Interpolate one interval behind live time.
final class UploadHistory {
    private final double[] rates = new double[32];
    private final long[] times = new long[32];
    private int size;
    private final Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path curve = new Path();
    private Shader line, fill;
    private int width,height;
    long latest(){return size==0?0:times[size-1];}
    void clear(){size=0;}
    void add(double rate){add(rate,SystemClock.elapsedRealtime());}
    void add(double rate,long time){
        if(size==rates.length){
            size--;
            System.arraycopy(rates,1,rates,0,size);
            System.arraycopy(times,1,times,0,size);
        }
        rates[size]=Math.max(0,rate);
        times[size++]=time;
    }
    Icon tile(){
        if(size<2)return null;
        Bitmap b=Bitmap.createBitmap(168,144,Bitmap.Config.ARGB_8888);
        Canvas c=new Canvas(b);

        draw(c,168,144,latest(),true);
        return Icon.createWithBitmap(b);
    }
    void draw(Canvas c,int w,int h,long now,boolean mini){
        if(size<2 || w<1 || h<1)return;
        if(w!=width||h!=height){
            width=w;height=h;
            line=new LinearGradient(0,0,w,0,new int[]{0xffff62aa,0xffac7aff,0xff578fff,0xff32e7ea,0xff69ffd0},null,Shader.TileMode.CLAMP);
            fill=new LinearGradient(0,0,0,h,new int[]{0x70557bff,0x3234d8fa,0x00125fff},null,Shader.TileMode.CLAMP);
        }
        int start=mini?Math.max(0,size-10):0;
        double peak=65536;
        for(int i=start;i<size;i++)peak=Math.max(peak,rates[i]);
        long end=Math.min(latest(),now);
        float span=mini?Math.max(2000,latest()-times[Math.max(0,size-10)]):60000;
        float stroke=h*(mini?.087f:.034f);
        float right=w-stroke*1.6f,x=0,y=0,first=0;
        curve.rewind();
        for(int i=start;i<size;i++){
            float nx=right+(times[i]-end)*(right-stroke)/span;
            float ny=h*(.86f-.72f*(float)(rates[i]/peak));
            if(i==start){first=nx;curve.moveTo(nx,ny);}
            else {
                float mid=(x+nx)*.5f;
                if(times[i]>end){
                    float t=Math.max(0,1f*(end-times[i-1])/Math.max(1,times[i]-times[i-1]));
                    ny=y+(ny-y)*t*t*(3-2*t);
                    nx=right;mid=(x+nx)*.5f;
                }
                curve.cubicTo(mid,y,mid,ny,nx,ny);
            }
            x=nx;y=ny;
            if(times[i]>=end)break;
        }
        c.save();c.clipRect(0,0,w,h);
        ink.reset();ink.setAntiAlias(true);ink.setStrokeCap(Paint.Cap.ROUND);
        ink.setStyle(Paint.Style.STROKE);ink.setShader(line);
        ink.setAlpha(45);ink.setStrokeWidth(stroke*2.5f);c.drawPath(curve,ink);
        ink.setAlpha(255);ink.setStrokeWidth(stroke);c.drawPath(curve,ink);
        curve.lineTo(x,h);curve.lineTo(first,h);curve.close();
        ink.setStyle(Paint.Style.FILL);ink.setShader(fill);c.drawPath(curve,ink);
        ink.setShader(null);ink.setColor(0x555affce);c.drawCircle(x,y,stroke*1.55f,ink);
        ink.setColor(0xffc6fff3);c.drawCircle(x,y,stroke*.88f,ink);
        c.restore();
    }
}
