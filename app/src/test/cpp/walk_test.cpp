#include <cassert>
#include <cmath>
bool estimate(const double*,int,double*,double);
int main() {
    double data[120]={}, result[5]={}, truth[]={.06,-.03,.08};
    for(int n=0;n<20;n++){
        double* p=data+n*6;
        p[0]=n%5-2;
        p[1]=n/5-1.5;
        p[2]=3+.1*n;
        double norm=0;
        for(int i=0;i<3;i++){
            p[i+3]=p[i]-truth[i];
            norm+=p[i+3]*p[i+3];
        }
        for(int i=0;i<3;i++) p[i+3]/=std::sqrt(norm);
        if(n%6==0) p[0]+=1;
    }
    assert(estimate(data,20,result,210));
    assert(result[3]==16 && result[4]<.1);
    for(int i=0;i<3;i++) assert(std::abs(result[i]-truth[i])<.002);
    assert(!estimate(data,7,result,210));
    for(int i=0;i<120;i++) data[i]=i%6==5 || i%6==2;
    assert(!estimate(data,20,result,210));
}
