// constants of the No-RT exposure stage; mirror of nav.post.ToneModel (the replay harness compares).
const int EX_BINS = 256;
const float EX_LOG_MIN = -10.0, EX_LOG_MAX = 6.0;
const int EX_TILE_PX = 128, EX_STRIDE = 4;
const float EX_TILE_SAMPLES = 1024.0;
const float EX_LOW = 0.35, EX_HIGH = 0.95;
const float EX_KEY_LOG = -0.73696559; // log2(ToneModel.KEY = 0.6)
const float EX_STRENGTH = 0.55, EX_EV_MIN = -1.5, EX_EV_MAX = 2.0;
const float EX_TAU_UP = 1.1, EX_TAU_DOWN = 0.4;

float exLuma(vec3 c) {
    return dot(c, vec3(0.2126, 0.7152, 0.0722));
}

int exBin(float y) {
    if (!(y > 0.0)) return 0;
    float t = (log2(y) - EX_LOG_MIN) / (EX_LOG_MAX - EX_LOG_MIN);
    return clamp(int(floor(t * float(EX_BINS))), 0, EX_BINS - 1);
}

float exBinCentre(int i) {
    return EX_LOG_MIN + (float(i) + 0.5) * (EX_LOG_MAX - EX_LOG_MIN) / float(EX_BINS);
}
