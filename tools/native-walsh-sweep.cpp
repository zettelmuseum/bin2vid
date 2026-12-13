#include "../app/src/main/cpp/artwork_core.h"
#include "../app/src/main/cpp/carrier_core.h"

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <vector>

namespace {
constexpr int kModes = 49;
constexpr int kFrames = kModes;
constexpr uint32_t kSeed = 0xA13F07C2u;
uint32_t next_random(uint32_t& s) {
    s ^= s << 13; s ^= s >> 17; s ^= s << 5; return s;
}
int reverse3(int v) { return ((v & 1) << 2) | (v & 2) | ((v & 4) >> 2); }
int natural_row(int sequency) {
    const int gray = sequency ^ (sequency >> 1);
    return reverse3(gray);
}
float walsh(int row, int pos) {
    unsigned v = static_cast<unsigned>(row & pos);
    v ^= v >> 2; v ^= v >> 1;
    return (v & 1u) ? -1.0f : 1.0f;
}
void make_art(std::vector<uint8_t>& ref, std::vector<uint8_t>& y,
              std::vector<uint8_t>& u, std::vector<uint8_t>& v) {
    const auto pixels = bin2vid::render_artwork(
        "Jeder Augenblick ist ein Anfang.", kSeed,
        "/usr/share/fonts/truetype/dejavu/DejaVuSerif-Bold.ttf");
    std::vector<uint8_t> remainder;
    bin2vid::artwork_to_yuv(pixels, y, remainder, u, v);
    ref.resize(pixels.size());
    for (size_t i=0;i<pixels.size();++i) {
        const uint32_t p=pixels[i];
        ref[i]=bin2vid::artwork_gray709((p>>16)&255,(p>>8)&255,p&255);
    }
}
}
int main(int argc,char**argv) {
    using namespace bin2vid;
    if(argc!=4 || (std::strcmp(argv[1],"encode") && std::strcmp(argv[1],"verify"))) {
        std::fprintf(stderr,"usage: %s encode|verify video.yuv|video.gray symbols.bin\n",argv[0]); return 2;
    }
    const bool enc=!std::strcmp(argv[1],"encode");
    FILE* vf=std::fopen(argv[2],enc?"wb":"rb");
    FILE* sf=std::fopen(argv[3],enc?"wb":"rb");
    if(!vf||!sf){std::perror("fopen");return 2;}
    std::vector<uint8_t> ref,y,u,v;
    make_art(ref,y,u,v);
    const size_t ys=static_cast<size_t>(kWidth)*kHeight, cs=ys/4;
    std::vector<uint8_t> frame(enc?ys+2*cs:ys);
    uint32_t rng=0x5a17c9e3u;
    long long total_errors[kModes]={};
    for(int mode=0;mode<kModes;++mode) {
        const int sx=mode/7+1, sy=mode%7+1;
        const int rx=natural_row(sx), ry=natural_row(sy);
        std::array<uint8_t,kCells> bits{};
        if(enc) {
            for(auto&b:bits)b=static_cast<uint8_t>(next_random(rng)>>31);
            std::copy(y.begin(),y.end(),frame.begin());
            std::copy(u.begin(),u.end(),frame.begin()+static_cast<long>(ys));
            std::copy(v.begin(),v.end(),frame.begin()+static_cast<long>(ys+cs));
            for(int cy=0;cy<kGridHeight;++cy) for(int cx=0;cx<kGridWidth;++cx) {
                const int cell=cy*kGridWidth+cx, ox=cx*8, oy=cy*8;
                const float sign=bits[cell]?1.0f:-1.0f;
                for(int yy=0;yy<8;++yy) for(int xx=0;xx<8;++xx) {
                    const float p=static_cast<float>(y[(oy+yy)*kWidth+ox+xx])
                        + sign*75.0f*walsh(rx,xx)*walsh(ry,yy)/8.0f;
                    frame[(oy+yy)*kWidth+ox+xx]=static_cast<uint8_t>(
                        std::max(0,std::min(255,static_cast<int>(std::lround(p)))));
                }
            }
            if(std::fwrite(frame.data(),1,frame.size(),vf)!=frame.size()
                || std::fwrite(bits.data(),1,bits.size(),sf)!=bits.size()) return 2;
        } else {
            if(std::fread(frame.data(),1,frame.size(),vf)!=frame.size()
                || std::fread(bits.data(),1,bits.size(),sf)!=bits.size()) return 2;
            for(int cy=0;cy<kGridHeight;++cy) for(int cx=0;cx<kGridWidth;++cx) {
                const int cell=cy*kGridWidth+cx, ox=cx*8, oy=cy*8;
                float corr=0.0f;
                for(int yy=0;yy<8;++yy) for(int xx=0;xx<8;++xx)
                    corr+=(static_cast<float>(frame[(oy+yy)*kWidth+ox+xx])-ref[(oy+yy)*kWidth+ox+xx])
                        *walsh(rx,xx)*walsh(ry,yy)/8.0f;
                const uint8_t decoded=corr>0.0f?1:0;
                if(decoded!=bits[cell])++total_errors[mode];
            }
        }
    }
    std::fclose(vf);std::fclose(sf);
    if(!enc) {
        std::printf("Walsh mode sweep on production artwork, 720p60 H.264; one mode/frame, 14400 bits/mode\n");
        for(int mode=0;mode<kModes;++mode) {
            const int sx=mode/7+1,sy=mode%7+1;
            std::printf("mode (%d,%d): %lld / %d errors (%.3f%%)\n",sx,sy,
                total_errors[mode],kCells,100.0*total_errors[mode]/kCells);
        }
    } else std::printf("Generated %d one-mode-per-frame Walsh probes on production artwork.\n",kFrames);
    return 0;
}
