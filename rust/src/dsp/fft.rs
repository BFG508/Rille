use super::common::PI_D;

/// Real-input FFT built on a split-array Stockham radix-2 kernel.
pub struct RealFft {
    n: usize,
    h: usize,
    re: Vec<f32>,
    im: Vec<f32>,
    tr: Vec<f32>,
    ti: Vec<f32>,
    cos_t: Vec<f32>,
    sin_t: Vec<f32>,
}

impl RealFft {
    pub fn new(size: usize) -> Self {
        let h = size / 2;
        let mut cos_t = Vec::with_capacity(h);
        let mut sin_t = Vec::with_capacity(h);
        for i in 0..h {
            let ang = 2.0 * PI_D * i as f64 / size as f64;
            cos_t.push(ang.cos() as f32);
            sin_t.push((-ang.sin()) as f32);
        }
        Self {
            n: size,
            h,
            re: vec![0.0; h],
            im: vec![0.0; h],
            tr: vec![0.0; h],
            ti: vec![0.0; h],
            cos_t,
            sin_t,
        }
    }

    #[inline]
    pub fn bins(&self) -> usize {
        self.h + 1
    }

    /// Writes `h + 1` bins into `re` and `im`.
    pub fn forward(&mut self, x: &[f32], re: &mut [f32], im: &mut [f32]) {
        let h = self.h;
        for i in 0..h {
            self.re[i] = x[2 * i];
            self.im[i] = x[2 * i + 1];
        }
        self.complex_fft();
        re[0] = self.re[0] + self.im[0];
        im[0] = 0.0;
        re[h] = self.re[0] - self.im[0];
        im[h] = 0.0;
        for k in 1..h {
            let m = h - k;
            let er = 0.5 * (self.re[k] + self.re[m]);
            let ei = 0.5 * (self.im[k] - self.im[m]);
            let dr = 0.5 * (self.im[k] + self.im[m]);
            let di = -0.5 * (self.re[k] - self.re[m]);
            let c = self.cos_t[k];
            let s = self.sin_t[k];
            re[k] = er + dr * c - di * s;
            im[k] = ei + dr * s + di * c;
        }
    }

    fn complex_fft(&mut self) {
        let h = self.h;
        let mut flipped = false;
        let mut len = h;
        let mut stride = 1usize;
        while len > 1 {
            let half = len / 2;
            let step = self.n / len;
            let (xr, xi, yr, yi) = if !flipped {
                (&self.re, &self.im, &mut self.tr, &mut self.ti)
            } else {
                (&self.tr, &self.ti, &mut self.re, &mut self.im)
            };
            for p in 0..half {
                let tw = p * step;
                let wr = self.cos_t[tw];
                let wi = self.sin_t[tw];
                let a_off = stride * p;
                let b_off = stride * (p + half);
                let c_off = stride * (2 * p);
                let d_off = stride * (2 * p + 1);
                for q in 0..stride {
                    let ar = xr[a_off + q];
                    let ai = xi[a_off + q];
                    let br = xr[b_off + q];
                    let bi = xi[b_off + q];
                    let sr = ar - br;
                    let si = ai - bi;
                    yr[c_off + q] = ar + br;
                    yi[c_off + q] = ai + bi;
                    yr[d_off + q] = sr * wr - si * wi;
                    yi[d_off + q] = sr * wi + si * wr;
                }
            }
            flipped = !flipped;
            len >>= 1;
            stride <<= 1;
        }
        if flipped {
            self.re.copy_from_slice(&self.tr);
            self.im.copy_from_slice(&self.ti);
        }
    }
}
