// the coloured light volume's addressing (CPU twin: nav.light.LightModel). The includer declares
//   `tags` (uint t[]: one tag per section slot) before including this file.
// 8^3 toroidal section slots of 16^3 voxels around the camera section cs: section s lives in slot s mod 8 per axis and the
// volume covers cs - 4 .. cs + 3. Tag: bit 31 valid, bit 30 fresh, bits 0..10 sx, 11..18 sy, 19..29 sz (wrapped).
const uint LV_SECTIONS = 8u;
const int LV_HALF = 4;
const uint LV_VALID = 0x80000000u, LV_FRESH = 0x40000000u, LV_COORDS = 0x3FFFFFFFu;

uint lvTagOf(ivec3 s) {
    return (uint(s.x) & 2047u) | ((uint(s.y) & 255u) << 11) | ((uint(s.z) & 2047u) << 19);
}

uint lvSlot(ivec3 s) {
    uvec3 q = uvec3(s & ivec3(7)); // floorMod 8 (two's complement)
    return (q.y * LV_SECTIONS + q.z) * LV_SECTIONS + q.x;
}

bool lvInside(ivec3 s, ivec3 cs) {
    return all(greaterThanEqual(s, cs - LV_HALF)) && all(lessThan(s, cs + LV_HALF));
}

uint lvIndex(ivec3 b) {
    ivec3 l = b & ivec3(15);
    return lvSlot(b >> 4) * 4096u + uint(l.y * 256 + l.z * 16 + l.x);
}

/** index of block b when its slot holds its section and is uploaded (fresh allowed: callers decide), else -1 */
int lvLookup(ivec3 b, ivec3 cs, bool rejectFresh) {
    ivec3 s = b >> 4;
    if (!lvInside(s, cs)) return -1;
    uint t = tags.t[lvSlot(s)];
    if ((t & LV_VALID) == 0u || (t & LV_COORDS) != lvTagOf(s)) return -1;
    if (rejectFresh && (t & LV_FRESH) != 0u) return -1;
    return int(lvIndex(b));
}

// hue / boost mixing weight = the light's ENERGY at its effective level (LitModel curve x 1e5, half-level steps:
// h = 2 x level + boost code - 8, clamped 0..37), so a brighter light dominates where pools meet (light adds as energy, not
// as level squared). Twin: nav.light.LightModel.HUE_WEIGHT (LightReplay checks the two tables are equal).
const uint LV_HUE_W[38] = uint[](1u, 85u, 170u, 310u, 450u, 885u, 1320u, 2400u, 3480u, 5615u, 7750u, 11150u, 14550u, 20255u,
    25960u, 36830u, 47700u, 63850u, 80000u, 90000u, 100000u, 107500u, 115000u, 121500u, 128000u, 133000u, 138000u, 141500u,
    145000u, 147500u, 150000u, 150000u, 150000u, 150000u, 150000u, 150000u, 150000u, 150000u);

/** weight of a light word's level (multiple of 16, 0..240) and boost code (0..15) */
uint lvHueWeight(uint level16, uint code) {
    int h = clamp(int(level16 >> 4) * 2 + int(code) - 8, 0, 37);
    return LV_HUE_W[h];
}
