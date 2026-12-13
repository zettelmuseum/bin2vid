#include "../app/src/main/cpp/packet_codec.h"
#include <cstdint>
#include <cstdio>
#include <vector>

static uint32_t next_random(uint32_t& s) {
    s ^= s << 13; s ^= s >> 17; s ^= s << 5; return s;
}
int main() {
    using namespace bin2vid;
    uint32_t state=0x6d2b79f5u;
    std::vector<uint8_t> source(kPacketPayloadBytes);
    for (auto& b:source) b=static_cast<uint8_t>(next_random(state)>>24);
    PacketHeader h;
    h.sequence=0; h.total_frames=1; h.original_length=source.size();
    h.packed_length=source.size(); h.file_crc=packet_crc32(source.data(),source.size());
    h.visual_seed=0xA13F07C2u; h.quote="Ein schöner Tag beginnt im Jetzt.";
    auto symbols=encode_packet_frame(h,source,0,source.size());
    auto decoded=decode_packet_frame(symbols);
    if(decoded.payload!=source || decoded.header.quote!=h.quote
            || decoded.header.file_crc!=h.file_crc) {
        std::fputs("FAIL: pristine native packet roundtrip\n",stderr); return 1;
    }
    for(int word=0;word<kPacketWordsPerFrame;++word) {
        for(int e=0;e<88;++e) {
            const int byte_index=(e*13+word*7)%kPacketCodewordBytes;
            const int bit_index = byte_index * 8;
            const int symbol_index = bit_index % kPacketCodewordSymbols;
            const int symbol_bit = kPacketBitsPerSymbol - 1
                    - bit_index / kPacketCodewordSymbols;
            symbols[packet_cell_position(kPacketDataStart+symbol_index*kPacketWordsPerFrame+word)]
                    ^= 1 << symbol_bit;
        }
    }
    for(int copy=0;copy<1;++copy)
        for(int n=0;n<kPacketHeaderSymbols;++n)
            symbols[packet_cell_position(kPacketPilotCells+copy*kPacketHeaderSymbols+n)]^=((1u << kPacketBitsPerSymbol)-1u);
    decoded=decode_packet_frame(symbols);
    if(decoded.payload!=source) {
        std::fputs("FAIL: native RS-corrected packet roundtrip\n",stderr); return 1;
    }
    std::vector<uint8_t> tail(source.begin(),source.begin()+731);
    h.sequence=2; h.total_frames=3;
    auto last=encode_packet_frame(h,tail,0,tail.size());
    auto last_decoded=decode_packet_frame(last);
    if(last_decoded.payload!=tail || last_decoded.header.sequence!=2
            || last_decoded.header.payload_length!=tail.size()) {
        std::fputs("FAIL: native partial-frame roundtrip\n",stderr); return 1;
    }
    std::printf("PASS: native packet codec: %zu bytes; RS(255,79), 18-way distributed header; correction through 88 byte errors/word\n",
            source.size());
    return 0;
}
