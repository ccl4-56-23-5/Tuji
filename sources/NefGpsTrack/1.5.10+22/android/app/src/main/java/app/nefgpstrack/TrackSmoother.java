package app.nefgpstrack;

import java.util.*;

/** Robust weighted position fit + acceleration regularization + stationary velocity penalty.
 * Banded Cholesky and IRLS: O(n) memory/time per iteration. No network or Android dependency. */
public final class TrackSmoother {
    public static final String VERSION="robust-stop-v3";
    public static double[][] smooth(double[][] p) {
        double[][] out=new double[p.length][2];
        int a=0;
        for(int i=1;i<=p.length;i++) if(i==p.length || p[i][0]-p[i-1][0]>120) {
            double[][] block=Arrays.copyOfRange(p,a,i), fit=fit(block);
            for(int k=0;k<fit.length;k++) out[a+k]=fit[k];a=i;
        }
        return out;
    }
    private static double distance(double[][] xy,int a,int b){
        return Math.hypot(xy[0][a]-xy[0][b],xy[1][a]-xy[1][b]);
    }
    private static void repairRuns(double[][] p,double[][] xy,double[] sig,double[] dt){
        int last=-1;
        for(int a=1;a<p.length-3;a++){
            if(a<=last)continue;
            for(int b=a+2;b<Math.min(a+7,p.length-1);b++){
                double span=p[b][0]-p[a][0];
                if(span<=0||span>120)break;
                boolean valid=true,weak=false;
                for(int k=a-1;k<=b;k++)if(dt[k]>60)valid=false;
                if(!valid)break;
                double v=Math.max(distance(xy,a-1,a)/dt[a-1],distance(xy,b,b+1)/dt[b]),pad=35;
                int speeds=0;
                for(int k:new int[]{a-1,a,b,b+1}){
                    if(p[k][5]!=1||sig[k]>20)valid=false;
                    if(p[k][4]>=0){speeds++;v=Math.max(v,p[k][4]);}
                    pad=Math.max(pad,5*sig[k]);
                }
                double limit=1.8*v+2;
                if(!valid||!fits(p,xy,a,b,limit,pad)||fits(p,xy,a,a+1,limit,pad)||fits(p,xy,b-1,b,limit,pad))continue;
                double[][] offsets=new double[b-a-1][2];
                for(int k=a+1;k<b;k++){
                    if(p[k][5]!=1||sig[k]>2*Math.max(sig[a],sig[b]))weak=true;
                    if(p[k][4]>limit||(k<b-1&&!fits(p,xy,k,k+1,limit,pad)))valid=false;
                    double f=(p[k][0]-p[a][0])/span;
                    double[] delta=offsets[k-a-1];
                    for(int j=0;j<2;j++)delta[j]=xy[j][k]-xy[j][a]-f*(xy[j][b]-xy[j][a]);
                    if(Math.hypot(delta[0],delta[1])<pad||delta[0]*offsets[0][0]+delta[1]*offsets[0][1]<=0)valid=false;
                }
                if(!valid||(speeds<3&&!weak))continue;
                for(int k=a+1;k<b;k++){
                    for(int j=0;j<2;j++)xy[j][k]-=offsets[k-a-1][j];
                    sig[k]=Math.max(sig[k],2*Math.max(sig[a],sig[b]));
                }
                last=b-1;
                break;
            }
        }
    }
    private static double cosine(double[][] xy,int a,int b,int c){
        double dot=0;
        for(double[] axis:xy)dot+=(axis[b]-axis[a])*(axis[c]-axis[b]);
        return dot/Math.max(1e-8,distance(xy,a,b)*distance(xy,b,c));
    }
    private static boolean fits(double[][] p,double[][] xy,int a,int b,double v,double margin){
        return distance(xy,a,b)<=v*(p[b][0]-p[a][0])+margin;
    }
    // Reject a spike only with two plausible flanks and an impossible out-and-back.
    // Relax the acceleration penalty at supported turns. Preserve the raw fixes.
    private static double[] motion(double[][] p,double[][] xy,double[] sig,double[] dt){
        double[] flex=new double[p.length];Arrays.fill(flex,1);
        for(int i=2;i+2<p.length;i++){
            boolean valid=true;
            double fastest=0,slowest=Double.MAX_VALUE,worst=0;
            for(int k=i-2;k<=i+2;k++){
                if(p[k][5]!=1||p[k][4]<0||p[k][3]>25||(k<i+2&&dt[k]>60))valid=false;
                fastest=Math.max(fastest,p[k][4]);slowest=Math.min(slowest,p[k][4]);
                worst=Math.max(worst,sig[k]);
            }
            if(!valid)continue;
            double v=2*fastest+2,margin=Math.max(25,4*worst);
            boolean left=fits(p,xy,i-1,i,v,margin),right=fits(p,xy,i,i+1,v,margin);
            if(!left&&!right&&fits(p,xy,i-2,i-1,v,margin)&&fits(p,xy,i+1,i+2,v,margin)
                    &&fits(p,xy,i-1,i+1,v,margin)){
                sig[i]=Math.max(sig[i],Math.max(distance(xy,i-1,i),distance(xy,i,i+1)));
            }else if(left&&right&&slowest>.3
                    &&Math.min(distance(xy,i-2,i),distance(xy,i,i+2))>Math.max(20,4*worst)
                    &&cosine(xy,i-2,i-1,i)>.7&&cosine(xy,i,i+1,i+2)>.7&&cosine(xy,i-2,i,i+2)<.35){
                flex[i]=4;
            }
        }
        return flex;
    }
    // rows: seconds, latitude, longitude, accuracy, speed (-1 unknown), GPS (1/0)
    private static double[][] fit(double[][] p) {
        int n=p.length;double[][] out=new double[n][2];if(n==0)return out;
        double[][] copy=new double[n][];for(int i=0;i<n;i++){copy[i]=p[i].clone();if(i>0){double delta=p[i][2]-copy[i-1][2];copy[i][2]=copy[i-1][2]+((delta+180)%360+360)%360-180;}}p=copy;
        double lat0=0,lon0=0;for(double[] r:p){lat0+=r[1]/n;lon0+=r[2]/n;}
        double scale=6371008.8*Math.PI/180, sx=scale*Math.max(1e-8,Math.cos(lat0*Math.PI/180));
        double[][] xy=new double[2][n];double[] sig=new double[n],dt=new double[Math.max(0,n-1)];
        for(int i=0;i<n;i++){xy[0][i]=(p[i][2]-lon0)*sx;xy[1][i]=(p[i][1]-lat0)*scale;sig[i]=Math.max(3,p[i][3])*(p[i][5]==1?1:4);if(i>0)dt[i-1]=Math.max(.05,p[i][0]-p[i-1][0]);}
        repairRuns(p,xy,sig,dt);
        boolean[] stop=new boolean[Math.max(0,n-1)];List<Integer> run=new ArrayList<>();
        for(int i=0;i<=n;i++){if(i<n&&p[i][5]!=1)continue;
            if(i<n&&p[i][4]>=0&&p[i][4]<=.3)run.add(i);
            else {if(run.size()>=4){int a=run.get(0),b=run.get(run.size()-1);double[] xs=new double[run.size()],ys=xs.clone(),ss=xs.clone();for(int j=0;j<run.size();j++){int k=run.get(j);xs[j]=xy[0][k];ys[j]=xy[1][k];ss[j]=sig[k];}double mx=median(xs),my=median(ys),spread=0;for(int k:run)spread=Math.max(spread,Math.hypot(xy[0][k]-mx,xy[1][k]-my));if(p[b][0]-p[a][0]>=40&&spread<=Math.max(50,2*median(ss)))for(int k=a;k<b;k++)stop[k]=true;}run.clear();}
        }
        double[] flex=motion(p,xy,sig,dt);
        double[][] fit=new double[2][];
        for(int axis=0;axis<2;axis++){
            double[] x=xy[axis].clone();
            for(int iter=0;iter<60;iter++){
                double[][] h=new double[n][3];double[] rhs=new double[n];
                for(int i=0;i<n;i++){double residual=(x[i]-xy[axis][i])/sig[i];double w=1/Math.sqrt(1+residual*residual)/(sig[i]*sig[i]);h[i][0]=w+1e-12;rhs[i]=w*xy[axis][i];}
                for(int i=1;i<n-1;i++){double q=.035*flex[i]*Math.max(1,(dt[i-1]+dt[i])/2);add(h,i-1,new double[]{1/dt[i-1]/q,(-1/dt[i-1]-1/dt[i])/q,1/dt[i]/q});}
                for(int i=0;i<n-1;i++)if(stop[i]){double q=Math.max(.2,.025*dt[i]);add(h,i,new double[]{-1/q,1/q});}
                double[] next=solve(h,rhs);double change=0;for(int i=0;i<n;i++)change=Math.max(change,Math.abs(next[i]-x[i]));x=next;if(change<1e-5)break;
            }fit[axis]=x;
        }
        for(int i=0;i<n;i++){out[i][0]=Math.max(-90,Math.min(90,lat0+fit[1][i]/scale));double lon=lon0+fit[0][i]/sx;out[i][1]=((lon+180)%360+360)%360-180;}return out;
    }
    private static double median(double[] v){Arrays.sort(v);return v.length%2==1?v[v.length/2]:(v[v.length/2-1]+v[v.length/2])/2;}
    private static void add(double[][] h,int start,double[] v){for(int j=0;j<v.length;j++)for(int k=0;k<=j;k++)h[start+j][j-k]+=v[j]*v[k];}
    private static double[] solve(double[][] a,double[] b){
        int n=b.length;double[][] l=new double[n][3];
        for(int i=0;i<n;i++)for(int j=Math.max(0,i-2);j<=i;j++){double sum=a[i][i-j];for(int k=Math.max(0,Math.max(i-2,j-2));k<j;k++)sum-=l[i][i-k]*l[j][j-k];l[i][i-j]=i==j?Math.sqrt(Math.max(sum,1e-14)):sum/l[j][0];}
        double[] y=new double[n],x=new double[n];for(int i=0;i<n;i++){double v=b[i];for(int j=Math.max(0,i-2);j<i;j++)v-=l[i][i-j]*y[j];y[i]=v/l[i][0];}
        for(int i=n-1;i>=0;i--){double v=y[i];for(int j=i+1;j<=Math.min(n-1,i+2);j++)v-=l[j][j-i]*x[j];x[i]=v/l[i][0];}return x;
    }
}
