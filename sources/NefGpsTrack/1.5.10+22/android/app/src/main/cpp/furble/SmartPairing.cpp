// furble, copyright (c) 2020 Guo-Rong Koh. MIT, see LICENSE.
// Keep the upstream pairing client intact and compile out device logging.
#include "SmartPairing.h"
#include <cstring>
#define ESP_LOGI(...) ((void)0)
namespace Furble {
NikonBase::Pairing::Pairing(const uint64_t timestamp, const id_t id) {
  m_Stage[0].stage = 0x01;
  m_Stage[0].timestamp = timestamp;
  m_Stage[0].id = id;
  m_Stage[1].stage = 0x02;
  m_Stage[2].stage = 0x03;
  m_Stage[3].stage = 0x04;
  m_Stage[4].stage = 0x05;

  m_Msg = &m_Stage[0];
}

const NikonBase::Pairing::msg_t *NikonBase::Pairing::getMessage(void) const {
  return m_Msg;
}

const std::vector<uint8_t> NikonSmart::SmartPairing::KEY = {0xff, 0xff, 0xaa, 0x55,
                                                            0x11, 0x22, 0x33, 0x00};
const std::array<std::array<uint32_t, 2>, 8> NikonSmart::SmartPairing::SALT = {
    {
     {0x704066e4u, 0x0433d552u},
     {0xed4b8facu, 0x15f7e47bu},
     {0x24471f11u, 0x8b5ea1fcu},
     {0x05960c31u, 0x2b8c7f41u},
     {0xfda588c1u, 0xeba8b1f3u},
     {0x99166056u, 0x1bd3d550u},
     {0xcd32687fu, 0xa9e28a30u},
     {0x2a8fe834u, 0xdec7ebf4u},

     }
};
NikonSmart::SmartPairing::SmartPairing(const uint64_t timestamp, const NikonBase::Pairing::id_t id)
    : NikonBase::Pairing(timestamp, id), Blowfish(KEY) {
  m_Stage[2].timestamp = timestamp;
}

void NikonSmart::SmartPairing::scramble(uint32_t *pL, uint32_t *pR) const {
  uint32_t xL = *pL;
  uint32_t xR = *pR;
  uint32_t tmp = 0;

  for (int i = 0; i < N; i++) {
    tmp = xL ^ m_P[i];
    xL = f(tmp) ^ xR;
    xR = tmp;
  }

  *pL = tmp ^ m_P[N + 1];
  *pR = xL ^ m_P[N];
}

std::array<uint32_t, 2> NikonSmart::SmartPairing::hash(const uint32_t *src, size_t len) const {
  uint32_t right = 0x05060708;
  uint32_t left = 0x01020304;
  uint32_t inL = 0;
  uint32_t inR = 0;

  for (uint16_t i = 0; i < len; i += 2) {
    inL = src[i] ^ left;
    inR = src[i + 1] ^ right;
    scramble(&inL, &inR);
    left = inL;
    right = inR;
  }

  return std::array<uint32_t, 2> {inL, inR};
}

int8_t NikonSmart::SmartPairing::findSaltIndex(const msg_t &msg) {
  for (size_t i = 0; i < SALT.size(); i++) {
    std::array<uint32_t, 6> s = {SALT[i][0],
                                 SALT[i][1],
                                 __builtin_bswap32(msg.timestampH),
                                 __builtin_bswap32(msg.timestampL),
                                 __builtin_bswap32(m_Stage[0].timestampH),
                                 __builtin_bswap32(m_Stage[0].timestampL)};
    std::array<uint32_t, 2> s2 = hash(s.data(), s.size());
    if ((s2[0] == __builtin_bswap32(msg.id.device) && (s2[1] == __builtin_bswap32(msg.id.nonce)))) {
      return i;
    }
  }
  return -1;
}

const NikonBase::Pairing::msg_t *NikonSmart::SmartPairing::processMessage(const msg_t &msg) {
  switch (msg.stage) {
    case 0:
      m_Msg = &m_Stage[0];
      return m_Msg;
    case 2:
    {
      m_Salt = findSaltIndex(msg);
      if (m_Salt >= 0) {
        std::array<uint32_t, 6> buffer = {SALT[m_Salt][0],
                                          SALT[m_Salt][1],
                                          __builtin_bswap32(m_Stage[0].timestampH),
                                          __builtin_bswap32(m_Stage[0].timestampL),
                                          __builtin_bswap32(msg.timestampH),
                                          __builtin_bswap32(msg.timestampL)};
        std::array<uint32_t, 2> s3 = hash(buffer.data(), buffer.size());
        m_Stage[2].id = {__builtin_bswap32(s3[0]), __builtin_bswap32(s3[1])};
        m_Msg = &m_Stage[2];

        m_Stage[3].timestamp = msg.timestamp;

        return m_Msg;
      }
    } break;
    case 4:
    {
      if (msg.timestamp == m_Stage[3].timestamp) {
        char serial[sizeof(msg.serial) + 1] = {0x00};
        strncpy(serial, msg.serial, sizeof(serial) - 1);

        ESP_LOGI(LOG_TAG, "Serial: %s", serial);
        m_Msg = &m_Stage[4];
        return m_Msg;
      }
    } break;
  }

  return nullptr;
}

}
