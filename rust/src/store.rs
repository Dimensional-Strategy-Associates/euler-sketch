use crate::error::Error;
use crate::sketch::MAX_BUCKET_COUNT;
use std::sync::OnceLock;

/// In-memory bucket counts for one sign: an open-addressing hash map from bucket index to count.
///
/// Memory grows with the number of non-empty buckets, not with the index span, so decoding a
/// sketch whose two buckets sit at opposite ends of the index range stays cheap. A count of 0
/// marks a free slot, since every stored bucket holds at least 1.
#[derive(Clone, Debug)]
pub(crate) struct Store {
    keys: Vec<i32>,
    counts: Vec<u64>,
    shift: u32,
    size: usize,
    /// Keys in ascending order, filled on first use and cleared when a new key arrives.
    sorted: OnceLock<Vec<i32>>,
}

impl Store {
    pub(crate) fn new() -> Store {
        Store::with_log2_capacity(4)
    }

    fn with_log2_capacity(log2_capacity: u32) -> Store {
        Store {
            keys: vec![0; 1 << log2_capacity],
            counts: vec![0; 1 << log2_capacity],
            shift: 32 - log2_capacity,
            size: 0,
            sorted: OnceLock::new(),
        }
    }

    #[inline]
    fn slot(&self, key: i32) -> usize {
        let mask = self.keys.len() - 1;
        let mut i = ((key as u32).wrapping_mul(0x9E37_79B9) >> self.shift) as usize;
        while self.counts[i] != 0 && self.keys[i] != key {
            i = (i + 1) & mask;
        }
        i
    }

    /// The count of a bucket, 0 when it is empty.
    pub(crate) fn get(&self, key: i32) -> u64 {
        self.counts[self.slot(key)]
    }

    /// Adds `delta` (at least 1) to a bucket. Fails, leaving the store unchanged, if the bucket
    /// would reach 2^56.
    #[inline]
    pub(crate) fn add(&mut self, key: i32, delta: u64) -> Result<(), Error> {
        let i = self.slot(key);
        let current = self.counts[i];
        if delta > MAX_BUCKET_COUNT - current {
            return Err(Error::CountLimit);
        }
        self.counts[i] = current + delta;
        if current == 0 {
            self.keys[i] = key;
            self.size += 1;
            self.sorted = OnceLock::new();
            if self.size * 2 > self.keys.len() {
                self.grow();
            }
        }
        Ok(())
    }

    fn grow(&mut self) {
        let old_keys = std::mem::take(&mut self.keys);
        let old_counts = std::mem::take(&mut self.counts);
        self.keys = vec![0; old_keys.len() * 2];
        self.counts = vec![0; old_keys.len() * 2];
        self.shift -= 1;
        for (key, count) in old_keys.into_iter().zip(old_counts) {
            if count != 0 {
                let i = self.slot(key);
                self.keys[i] = key;
                self.counts[i] = count;
            }
        }
    }

    /// Non-empty buckets as (index, count), in no particular order.
    pub(crate) fn iter(&self) -> impl Iterator<Item = (i32, u64)> + '_ {
        self.keys
            .iter()
            .zip(&self.counts)
            .filter(|(_, &count)| count != 0)
            .map(|(&key, &count)| (key, count))
    }

    /// Non-empty bucket indexes in ascending order.
    pub(crate) fn sorted_keys(&self) -> &[i32] {
        self.sorted.get_or_init(|| {
            let mut out: Vec<i32> = self.iter().map(|(key, _)| key).collect();
            out.sort_unstable();
            out
        })
    }

    /// Fails if adding every bucket of `other` would push any bucket to 2^56.
    pub(crate) fn check_add_all(&self, other: &Store) -> Result<(), Error> {
        for (key, count) in other.iter() {
            if count > MAX_BUCKET_COUNT - self.get(key) {
                return Err(Error::CountLimit);
            }
        }
        Ok(())
    }

    /// Adds every bucket of `other`. Call [`Store::check_add_all`] first to keep this atomic.
    pub(crate) fn add_all(&mut self, other: &Store) -> Result<(), Error> {
        for (key, count) in other.iter() {
            self.add(key, count)?;
        }
        Ok(())
    }

    /// A new store with every bucket j moved to floor(j / k), rounding toward minus infinity.
    pub(crate) fn folded(&self, k: u32) -> Result<Store, Error> {
        let mut out = Store::new();
        for (key, count) in self.iter() {
            out.add(key.div_euclid(k as i32), count)?;
        }
        Ok(out)
    }
}

impl PartialEq for Store {
    fn eq(&self, other: &Store) -> bool {
        self.size == other.size && self.iter().all(|(key, count)| other.get(key) == count)
    }
}

#[cfg(test)]
mod tests {
    use super::Store;

    #[test]
    fn adds_grows_and_sorts() {
        let mut store = Store::new();
        for key in (-500..500).rev() {
            store.add(key * 7919, 1).unwrap();
            store.add(key * 7919, 2).unwrap();
        }
        assert_eq!(store.sorted_keys().len(), 1000);
        assert!(store.sorted_keys().windows(2).all(|w| w[0] < w[1]));
        assert_eq!(store.get(-500 * 7919), 3);
        assert_eq!(store.get(1), 0);
        store.add(1, 5).unwrap();
        assert_eq!(store.sorted_keys().len(), 1001);
    }

    #[test]
    fn folds_toward_minus_infinity() {
        let mut store = Store::new();
        for key in [-4, -3, -1, 0, 1, 3] {
            store.add(key, 1).unwrap();
        }
        let folded = store.folded(2).unwrap();
        assert_eq!(folded.sorted_keys(), &[-2, -1, 0, 1]);
        assert_eq!(folded.get(-2), 2);
        assert_eq!(folded.get(-1), 1);
        assert_eq!(folded.get(0), 2);
        assert_eq!(folded.get(1), 1);
    }

    #[test]
    fn refuses_a_count_of_two_to_the_56() {
        let mut store = Store::new();
        store.add(0, (1 << 56) - 1).unwrap();
        assert!(store.add(0, 1).is_err());
        assert_eq!(store.get(0), (1 << 56) - 1);
    }
}
