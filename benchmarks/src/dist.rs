//! Distributions as data: a dataset is a tree of these, sampled one value at a time.
//!
//! The tree is also what the catalog prints, so the parameters in `datasets.json` are the
//! parameters the generator used, with nothing kept anywhere else.

use crate::rng::Rng;
use eulersketch::fdlibm::{exp, log};

#[derive(Clone, Debug)]
pub enum D {
    /// A point mass: every draw is this value.
    Const(f64),
    /// Uniform between two values.
    Uniform(f64, f64),
    /// Normal with a mean and a standard deviation.
    Normal(f64, f64),
    /// exp(mu + sigma × z) for a standard normal z.
    LogNormal(f64, f64),
    /// Exponential with a mean.
    Exponential(f64),
    /// Gamma with a shape and a scale.
    Gamma(f64, f64),
    /// Weibull with a shape and a scale.
    Weibull(f64, f64),
    /// Pareto with a minimum and a shape: minimum × u^(−1/shape).
    Pareto(f64, f64),
    /// Uniform on a log scale between two positive values.
    LogUniform(f64, f64),
    /// Student's t with the given degrees of freedom.
    StudentT(f64),
    /// Beta with two shapes.
    Beta(f64, f64),
    /// Poisson with a mean.
    Poisson(f64),
    /// Negative binomial with a shape r and a mean: a Poisson whose mean is gamma-distributed.
    NegBin(f64, f64),
    /// One of a list of values, by weight.
    Choice {
        values: Vec<f64>,
        weights: Vec<f64>,
        cum: Vec<f64>,
    },
    /// One of several distributions, by weight.
    Mix {
        parts: Vec<D>,
        weights: Vec<f64>,
        cum: Vec<f64>,
    },
    /// A draw plus a constant.
    Shift(Box<D>, f64),
    /// A draw times a constant.
    Scale(Box<D>, f64),
    /// A draw negated.
    Neg(Box<D>),
    /// A draw rounded to the nearest 1/units: round(x × units) / units.
    Quantize(Box<D>, f64),
    /// A draw rounded down to a whole number.
    Floor(Box<D>),
    /// A draw limited to a range. Draws outside it become the nearer limit.
    Clamp(Box<D>, f64, f64),
    /// The sum of k draws, k uniform from min to max, rounded to whole hundredths.
    SumOf(Box<D>, u64, u64),
    /// Events grouped by user. Each user has a level exp(user_sigma × z) and contributes
    /// 1 + Poisson(mean_extra_events) events, each the level times exp(event_sigma × z).
    ClusteredEvents {
        user_sigma: f64,
        event_sigma: f64,
        mean_extra_events: f64,
    },
}

fn cumulative(weights: &[f64]) -> Vec<f64> {
    let total: f64 = weights.iter().sum();
    let mut running = 0.0;
    let mut cum: Vec<f64> = weights
        .iter()
        .map(|w| {
            running += w;
            running / total
        })
        .collect();
    *cum.last_mut().unwrap() = 1.0;
    cum
}

pub fn choice(items: &[(f64, f64)]) -> D {
    let weights: Vec<f64> = items.iter().map(|x| x.0).collect();
    D::Choice {
        values: items.iter().map(|x| x.1).collect(),
        cum: cumulative(&weights),
        weights,
    }
}

pub fn mix(items: Vec<(f64, D)>) -> D {
    let weights: Vec<f64> = items.iter().map(|x| x.0).collect();
    D::Mix {
        cum: cumulative(&weights),
        weights,
        parts: items.into_iter().map(|x| x.1).collect(),
    }
}

/// Whole numbers 1 to n with weight k^(−exponent).
pub fn zipf(n: u64, exponent: f64) -> D {
    let items: Vec<(f64, f64)> = (1..=n)
        .map(|k| (exp(-exponent * log(k as f64)), k as f64))
        .collect();
    choice(&items)
}

fn pick(cum: &[f64], u: f64) -> usize {
    cum.partition_point(|c| *c <= u).min(cum.len() - 1)
}

/// Draws values from a distribution. It owns the generator and the state of a clustered stream.
pub struct Sampler {
    pub rng: Rng,
    cluster_left: u64,
    cluster_level: f64,
}

impl Sampler {
    pub fn new(seed: u64) -> Sampler {
        Sampler {
            rng: Rng::from_seed(seed),
            cluster_left: 0,
            cluster_level: 1.0,
        }
    }

    pub fn draw(&mut self, d: &D) -> f64 {
        match d {
            D::Const(v) => *v,
            D::Uniform(a, b) => a + (b - a) * self.rng.open01(),
            D::Normal(mean, sd) => mean + sd * self.rng.normal(),
            D::LogNormal(mu, sigma) => exp(mu + sigma * self.rng.normal()),
            D::Exponential(mean) => mean * self.rng.exponential(),
            D::Gamma(shape, scale) => scale * self.rng.gamma(*shape),
            D::Weibull(shape, scale) => scale * exp(log(self.rng.exponential()) / shape),
            D::Pareto(min, shape) => min * exp(-log(self.rng.open01()) / shape),
            D::LogUniform(lo, hi) => {
                let (a, b) = (log(*lo), log(*hi));
                exp(a + (b - a) * self.rng.open01())
            }
            D::StudentT(df) => {
                let z = self.rng.normal();
                let chi2 = 2.0 * self.rng.gamma(df / 2.0);
                z / (chi2 / df).sqrt()
            }
            D::Beta(a, b) => {
                let x = self.rng.gamma(*a);
                let y = self.rng.gamma(*b);
                x / (x + y)
            }
            D::Poisson(lambda) => self.rng.poisson(*lambda),
            D::NegBin(r, mean) => {
                let lambda = self.rng.gamma(*r) * (mean / r);
                self.rng.poisson(lambda)
            }
            D::Choice { values, cum, .. } => values[pick(cum, self.rng.open01())],
            D::Mix { parts, cum, .. } => {
                let i = pick(cum, self.rng.open01());
                self.draw(&parts[i])
            }
            D::Shift(inner, c) => self.draw(inner) + c,
            D::Scale(inner, c) => self.draw(inner) * c,
            D::Neg(inner) => -self.draw(inner),
            D::Quantize(inner, units) => (self.draw(inner) * units).round() / units,
            D::Floor(inner) => self.draw(inner).floor(),
            D::Clamp(inner, lo, hi) => self.draw(inner).max(*lo).min(*hi),
            D::SumOf(inner, min, max) => {
                let k = min + self.rng.below(max - min + 1);
                let mut total = 0.0;
                for _ in 0..k {
                    total += self.draw(inner);
                }
                (total * 100.0).round() / 100.0
            }
            D::ClusteredEvents {
                user_sigma,
                event_sigma,
                mean_extra_events,
            } => {
                if self.cluster_left == 0 {
                    self.cluster_level = exp(user_sigma * self.rng.normal());
                    self.cluster_left = 1 + self.rng.poisson(*mean_extra_events) as u64;
                }
                self.cluster_left -= 1;
                self.cluster_level * exp(event_sigma * self.rng.normal())
            }
        }
    }
}

fn num(v: f64) -> String {
    format!("{v:?}")
}

fn list(values: &[f64]) -> String {
    format!(
        "[{}]",
        values
            .iter()
            .map(|v| num(*v))
            .collect::<Vec<_>>()
            .join(", ")
    )
}

impl D {
    /// The distribution and every parameter, as a JSON object.
    pub fn json(&self) -> String {
        match self {
            D::Const(v) => format!("{{\"kind\": \"point\", \"value\": {}}}", num(*v)),
            D::Uniform(a, b) => {
                format!("{{\"kind\": \"uniform\", \"low\": {}, \"high\": {}}}", num(*a), num(*b))
            }
            D::Normal(m, s) => {
                format!("{{\"kind\": \"normal\", \"mean\": {}, \"sd\": {}}}", num(*m), num(*s))
            }
            D::LogNormal(m, s) => {
                format!("{{\"kind\": \"lognormal\", \"mu\": {}, \"sigma\": {}}}", num(*m), num(*s))
            }
            D::Exponential(m) => format!("{{\"kind\": \"exponential\", \"mean\": {}}}", num(*m)),
            D::Gamma(k, s) => {
                format!("{{\"kind\": \"gamma\", \"shape\": {}, \"scale\": {}}}", num(*k), num(*s))
            }
            D::Weibull(k, s) => {
                format!("{{\"kind\": \"weibull\", \"shape\": {}, \"scale\": {}}}", num(*k), num(*s))
            }
            D::Pareto(m, a) => {
                format!("{{\"kind\": \"pareto\", \"minimum\": {}, \"shape\": {}}}", num(*m), num(*a))
            }
            D::LogUniform(a, b) => {
                format!("{{\"kind\": \"loguniform\", \"low\": {}, \"high\": {}}}", num(*a), num(*b))
            }
            D::StudentT(df) => format!("{{\"kind\": \"student_t\", \"df\": {}}}", num(*df)),
            D::Beta(a, b) => format!("{{\"kind\": \"beta\", \"a\": {}, \"b\": {}}}", num(*a), num(*b)),
            D::Poisson(l) => format!("{{\"kind\": \"poisson\", \"mean\": {}}}", num(*l)),
            D::NegBin(r, m) => {
                format!("{{\"kind\": \"negative_binomial\", \"r\": {}, \"mean\": {}}}", num(*r), num(*m))
            }
            D::Choice { values, weights, .. } => {
                if values.len() > 40 {
                    format!(
                        "{{\"kind\": \"choice\", \"count\": {}, \"first_values\": {}, \"first_weights\": {}, \"note\": \"whole numbers 1 to count, weight k^(-exponent); see catalog.rs\"}}",
                        values.len(),
                        list(&values[..5]),
                        list(&weights[..5])
                    )
                } else {
                    format!(
                        "{{\"kind\": \"choice\", \"values\": {}, \"weights\": {}}}",
                        list(values),
                        list(weights)
                    )
                }
            }
            D::Mix { parts, weights, .. } => {
                let items: Vec<String> = parts
                    .iter()
                    .zip(weights)
                    .map(|(p, w)| format!("{{\"weight\": {}, \"of\": {}}}", num(*w), p.json()))
                    .collect();
                format!("{{\"kind\": \"mixture\", \"parts\": [{}]}}", items.join(", "))
            }
            D::Shift(d, c) => format!("{{\"kind\": \"shift\", \"by\": {}, \"of\": {}}}", num(*c), d.json()),
            D::Scale(d, c) => format!("{{\"kind\": \"scale\", \"by\": {}, \"of\": {}}}", num(*c), d.json()),
            D::Neg(d) => format!("{{\"kind\": \"negate\", \"of\": {}}}", d.json()),
            D::Quantize(d, u) => {
                format!("{{\"kind\": \"quantize\", \"units_per_one\": {}, \"of\": {}}}", num(*u), d.json())
            }
            D::Floor(d) => format!("{{\"kind\": \"floor\", \"of\": {}}}", d.json()),
            D::Clamp(d, lo, hi) => format!(
                "{{\"kind\": \"clamp\", \"low\": {}, \"high\": {}, \"of\": {}}}",
                num(*lo),
                num(*hi),
                d.json()
            ),
            D::SumOf(d, a, b) => format!(
                "{{\"kind\": \"sum_of\", \"min_items\": {a}, \"max_items\": {b}, \"of\": {}}}",
                d.json()
            ),
            D::ClusteredEvents { user_sigma, event_sigma, mean_extra_events } => format!(
                "{{\"kind\": \"clustered_events\", \"user_sigma\": {}, \"event_sigma\": {}, \"mean_extra_events\": {}}}",
                num(*user_sigma),
                num(*event_sigma),
                num(*mean_extra_events)
            ),
        }
    }
}
