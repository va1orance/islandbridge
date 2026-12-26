package app.valorance.islandbridge;

import android.app.*;
import android.content.*;
import android.os.*;
import android.graphics.*;
import android.view.*;
import android.widget.*;

public class FlowActivity extends Activity {
    private int dp(int n){return Math.round(getResources().getDisplayMetrics().density*n);}
    private TextView label(LinearLayout parent,String text,int sp,int color){
        TextView t=new TextView(this);
        t.setText(text);t.setTextColor(color);t.setTextSize(sp);
        parent.addView(t);return t;
    }
    private boolean visible;
    @Override protected void onResume(){super.onResume();visible=true;if(graph!=null)graph.invalidate();}
    @Override protected void onPause(){visible=false;super.onPause();}
    private View graph;
    @Override public void onCreate(Bundle state){
        super.onCreate(state);
        if(!getIntent().getBooleanExtra("demo",false)) getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        boolean demo=getIntent().getBooleanExtra("demo",false);
        IslandListenerService svc=IslandListenerService.getActiveInstance();
        if(!demo&&(svc==null||!svc.live())){finish();return;}
        UploadHistory data=demo?new UploadHistory():svc.history;
        if(demo){
            long now=SystemClock.elapsedRealtime();
            for(int i=0;i<=30;i++)data.add((.56+.24*Math.sin(i*.61)+.15*Math.cos(i*1.35))*2100000,now-(30-i)*2000);
        }
        FrameLayout root=new FrameLayout(this);
        root.setBackgroundColor(demo?0xff070910:0x66000000);root.setOnClickListener(v->finish());
        root.setOnApplyWindowInsetsListener((v,insets)->{
            Insets bars=insets.getInsets(WindowInsets.Type.systemBars()|WindowInsets.Type.displayCutout());
            v.setPadding(0,bars.top,0,bars.bottom);return insets;
        });
        LinearLayout card=new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);card.setClickable(true);
        card.setPadding(dp(22),dp(19),dp(22),dp(14));
        android.graphics.drawable.GradientDrawable bg=new android.graphics.drawable.GradientDrawable(
            android.graphics.drawable.GradientDrawable.Orientation.TL_BR,new int[]{0xff19172b,0xff090b12,0xff071519});
        bg.setCornerRadius(dp(34));bg.setStroke(dp(1),0x30ffffff);card.setBackground(bg);
        FrameLayout.LayoutParams lp=new FrameLayout.LayoutParams(Math.min(dp(430),getResources().getDisplayMetrics().widthPixels-dp(24)),-2,Gravity.TOP|Gravity.CENTER_HORIZONTAL);
        lp.topMargin=dp(8);root.addView(card,lp);
        LinearLayout head=new LinearLayout(this);head.setGravity(Gravity.CENTER_VERTICAL);card.addView(head);
        ImageView icon=new ImageView(this);
        if(!demo && svc.art()!=null)icon.setImageIcon(svc.art());
        else try{icon.setImageDrawable(getPackageManager().getApplicationIcon("app.alextran.immich"));}catch(Exception ignored){}
        head.addView(icon,dp(40),dp(40));
        LinearLayout stack=new LinearLayout(this);stack.setOrientation(LinearLayout.VERTICAL);stack.setPadding(dp(12),0,0,0);
        head.addView(stack,new LinearLayout.LayoutParams(0,-2,1));
        label(stack,demo?"Sample upload":"Immich Backup",16,Color.WHITE).setTypeface(Typeface.DEFAULT_BOLD);
        TextView detail=label(stack,"",12,0xffacb6cd);
        TextView close=label(head,"×",24,0xffcbccda);close.setGravity(Gravity.CENTER);close.setWidth(dp(44));close.setHeight(dp(44));close.setContentDescription("Close");close.setOnClickListener(v->finish());
        TextView rate=label(card,"",32,0xff7af6dc);rate.setTypeface(Typeface.create("sans-serif-medium",0));rate.setPadding(0,dp(14),0,0);
        graph=new View(this){
            long last=-1;
            protected void onDraw(Canvas c){
                if(!demo&&(!svc.live()||svc!=IslandListenerService.getActiveInstance())){finish();return;}
                long now=SystemClock.elapsedRealtime();
                if(last!=data.latest()){
                    last=data.latest();
                    rate.setText(demo?"1.42 MB/s":svc.rate());
                    detail.setText(demo?"Illustrative data":svc.summary());
                }
                data.draw(c,getWidth(),getHeight(),now-2000,false);
                if(visible && !demo){
                    if(now-last<2050)postInvalidateOnAnimation();
                    else postInvalidateDelayed(150);
                }
            }
        };
        card.addView(graph,-1,dp(94));
        LinearLayout foot=new LinearLayout(this);foot.setGravity(Gravity.CENTER_VERTICAL);card.addView(foot);
        label(foot,"60s ago",12,0xff9ea6bd).setLayoutParams(new LinearLayout.LayoutParams(0,-2,1));
        label(foot,"Now",12,0xff94eddf);
        if(!demo){
            TextView open=label(card,"Open Immich   ↗",14,0xffb3bcff);open.setGravity(Gravity.CENTER);open.setHeight(dp(44));
            open.setOnClickListener(v->{svc.openUpload();finish();});
        }
        card.setOnTouchListener(new View.OnTouchListener(){
            float offset;
            public boolean onTouch(View view,MotionEvent e){
                if(e.getActionMasked()==MotionEvent.ACTION_DOWN)offset=e.getRawY()-view.getTranslationY();
                if(e.getActionMasked()==MotionEvent.ACTION_MOVE){
                    int limit=root.getHeight()-root.getPaddingBottom()-card.getBottom()-dp(12);
                    view.setTranslationY(Math.max(0,Math.min(limit,e.getRawY()-offset)));
                }
                return true;
            }
        });
        setContentView(root);card.setPivotY(0);card.setAlpha(0);card.setScaleX(.78f);card.setScaleY(.65f);
        card.animate().alpha(1).scaleX(1).scaleY(1).setDuration(310).setInterpolator(new android.view.animation.PathInterpolator(.2f,.85f,.25f,1)).start();
    }
}
