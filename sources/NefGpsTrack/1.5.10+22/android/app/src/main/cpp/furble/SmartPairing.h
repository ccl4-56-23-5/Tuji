// furble, copyright (c) 2020 Guo-Rong Koh. MIT, see LICENSE.
// Portable classes only. BLE I/O and Android system bonding live outside this library.
#pragma once
#include "Blowfish.h"
namespace Furble {
class NikonBase {
 public:
  class Pairing {
   public:
    /** Identifier. */
    typedef struct __attribute__((packed)) _id_t {
      uint32_t device;  // sent in manufacturer data in reconnect
      uint32_t nonce;
    } id_t;

    /** Pairing message. */
    typedef struct __attribute__((packed)) _msg_t {
      uint8_t stage;
      union {
        struct __attribute__((packed)) {
          uint32_t timestampH;
          uint32_t timestampL;
        };
        uint64_t timestamp;
      };
      union {
        id_t id;
        char serial[8];
      };
    } msg_t;

    virtual ~Pairing() = default;

    virtual const msg_t *processMessage(const msg_t &msg) = 0;
    const msg_t *getMessage(void) const;

   protected:
    Pairing(const uint64_t timestamp, const id_t id);

    msg_t *m_Msg = nullptr;
    std::array<msg_t, 5> m_Stage;

   private:
  };

};
class NikonSmart: public NikonBase {
 public:
  class SmartPairing: public NikonBase::Pairing, private Blowfish {
   public:
    SmartPairing(const uint64_t timestamp, const NikonBase::Pairing::id_t id);
    const msg_t *processMessage(const msg_t &msg) override final;
    std::array<uint32_t, 2> hash(const uint32_t *src, size_t len) const;

   private:
    void scramble(uint32_t *pL, uint32_t *pR) const;
    int8_t findSaltIndex(const msg_t &msg);

    static const std::vector<uint8_t> KEY;
    static const std::array<std::array<uint32_t, 2>, 8> SALT;
    int8_t m_Salt = -1;
  };

};
}
