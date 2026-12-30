#include <cmath>
#include <algorithm>
#ifdef __ANDROID__
#include <jni.h>
#endif

// Fixed inertial orientation. Each observation is [landmark - previous camera,
// world unit bearing]. Solve for translation by robust point-to-ray distances.
bool estimate(const double *data, int count, double *x, double focal) {
    if (count < 8 || !(focal > 0)) return false;
    double prior[3] = {x[0], x[1], x[2]};
    for (int iter=0; iter<=5; ++iter) {
        double a[3][4] = {};
        int good = 0;
        double squared = 0;
        for (int n=0; n<count; ++n) {
            auto p = data + n*6;
            auto u = p+3;
            double z=0, r=0;
            for(int i=0;i<3;++i) z += (p[i]-x[i])*u[i];
            if (z < .25) continue;
            for(int i=0;i<3;++i) {
                double d=p[i]-x[i]-z*u[i];
                r += d*d;
            }
            double error = std::sqrt(r)*focal/z;
            if (error < 2.5) { ++good; squared += error*error; }
            if (iter >= 2 && error > 5) continue;
            double weight = 1/(z*z*std::max(1.,error/2));
            for(int i=0;i<3;++i) for(int j=0;j<3;++j) {
                double v = weight*((i==j)-u[i]*u[j]);
                a[i][j]+=v;
                a[i][3]+=v*p[j];
            }
        }
        if (iter==5) {
            if (good < 8 || good*2<=count) return false;
            x[3]=good;
            x[4]=std::sqrt(squared/good);
            return true;
        }
        double trace = a[0][0]+a[1][1]+a[2][2];
        if (trace < 1e-8) return false;
        for(int i=0;i<3;++i) {
            a[i][i]+=trace*.001;
            a[i][3]+=trace*.001*prior[i];
        }
        for(int i=0;i<3;++i) {
            double pivot=a[i][i];
            if (pivot < trace*.006) return false;
            for(int j=i;j<4;++j) a[i][j]/=pivot;
            for(int k=0;k<3;++k) if(k!=i) {
                double factor=a[k][i];
                for(int j=i;j<4;++j) a[k][j]-=factor*a[i][j];
            }
        }
        for(int i=0;i<3;++i) x[i]=a[i][3];
    }
    return false;
}
#ifdef __ANDROID__
extern "C" JNIEXPORT jboolean JNICALL
Java_com_sensorlab_android_ui_trajectory_NativePose_solve(JNIEnv* env, jobject,
    jdoubleArray input, jdoubleArray result, jdouble focal) {
    int len=env->GetArrayLength(input);
    if(len%6 || env->GetArrayLength(result)<5) return false;
    double x[5]={};
    env->GetDoubleArrayRegion(result,0,3,x);
    auto data=env->GetDoubleArrayElements(input,nullptr);
    if(!data) return false;
    bool ok=estimate(data,len/6,x,focal);
    env->ReleaseDoubleArrayElements(input,data,JNI_ABORT);
    if(ok) env->SetDoubleArrayRegion(result,0,5,x);
    return ok;
}
#endif
