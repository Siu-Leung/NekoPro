package cachefile

import (
	"bytes"
	"net/netip"
	"os"

	"github.com/sagernet/bbolt"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing/common/logger"
	M "github.com/sagernet/sing/common/metadata"
)

const fakeipBucketPrefix = "fakeip_"

var (
	bucketFakeIP        = []byte(fakeipBucketPrefix + "address")
	bucketFakeIPDomain4 = []byte(fakeipBucketPrefix + "domain4")
	bucketFakeIPDomain6 = []byte(fakeipBucketPrefix + "domain6")
	keyMetadata         = []byte(fakeipBucketPrefix + "metadata")
)

func (c *CacheFile) FakeIPMetadata() *adapter.FakeIPMetadata {
	var metadata adapter.FakeIPMetadata
	err := c.view(func(tx *bbolt.Tx) error {
		bucket := c.bucket(tx, bucketFakeIP)
		if bucket == nil {
			return os.ErrNotExist
		}
		metadataBinary := bucket.Get(keyMetadata)
		if len(metadataBinary) == 0 {
			return os.ErrInvalid
		}
		return metadata.UnmarshalBinary(metadataBinary)
	})
	if err != nil {
		return nil
	}
	return &metadata
}

func (c *CacheFile) FakeIPSaveMetadata(metadata *adapter.FakeIPMetadata) error {
	return c.batch(func(tx *bbolt.Tx) error {
		return c.putFakeIPMetadata(tx, metadata)
	})
}

// FakeIPResetFamilies deletes the selected families' mappings and updates
// allocator metadata atomically, without disturbing the other family or cache ID.
func (c *CacheFile) FakeIPResetFamilies(metadata *adapter.FakeIPMetadata, reset4, reset6 bool) error {
	c.saveFakeIPWriteMu.Lock()
	defer c.saveFakeIPWriteMu.Unlock()
	err := c.update(func(tx *bbolt.Tx) error {
		if reset4 {
			if err := c.deleteBucket(tx, bucketFakeIPDomain4); err != nil {
				return err
			}
		}
		if reset6 {
			if err := c.deleteBucket(tx, bucketFakeIPDomain6); err != nil {
				return err
			}
		}
		if bucket := c.bucket(tx, bucketFakeIP); bucket != nil {
			var addresses [][]byte
			cursor := bucket.Cursor()
			for key, _ := cursor.First(); key != nil; key, _ = cursor.Next() {
				// Address keys are raw 4- or 16-byte IPs; leave other keys alone.
				if (len(key) == 4 && reset4) || (len(key) == 16 && reset6) {
					addresses = append(addresses, bytes.Clone(key))
				}
			}
			for _, address := range addresses {
				if err := bucket.Delete(address); err != nil {
					return err
				}
			}
		}
		return c.putFakeIPMetadata(tx, metadata)
	})
	if err != nil {
		return err
	}
	// Invalidate queued writes for just these families before releasing
	// saveFakeIPWriteMu and allowing their workers to run again.
	c.saveFakeIPAccess.Lock()
	if reset4 {
		clear(c.saveAddress4)
	}
	if reset6 {
		clear(c.saveAddress6)
	}
	for address := range c.saveDomain {
		if (address.Is4() && reset4) || (!address.Is4() && reset6) {
			delete(c.saveDomain, address)
		}
	}
	c.saveFakeIPAccess.Unlock()
	return nil
}

func (c *CacheFile) FakeIPReserve(metadata *adapter.FakeIPMetadata, current netip.Addr, reservedEnd netip.Addr) error {
	return c.batch(func(tx *bbolt.Tx) error {
		err := c.putFakeIPMetadata(tx, metadata)
		if err != nil {
			return err
		}
		return c.deleteFakeIPRange(tx, current, reservedEnd)
	})
}

func (c *CacheFile) putFakeIPMetadata(tx *bbolt.Tx, metadata *adapter.FakeIPMetadata) error {
	bucket, err := c.createBucket(tx, bucketFakeIP)
	if err != nil {
		return err
	}
	metadataBinary, err := metadata.MarshalBinary()
	if err != nil {
		return err
	}
	return bucket.Put(keyMetadata, metadataBinary)
}

func (c *CacheFile) deleteFakeIPRange(tx *bbolt.Tx, current netip.Addr, reservedEnd netip.Addr) error {
	bucket := c.bucket(tx, bucketFakeIP)
	if bucket == nil {
		return nil
	}
	var domainBucket *bbolt.Bucket
	if current.Is4() {
		domainBucket = c.bucket(tx, bucketFakeIPDomain4)
	} else {
		domainBucket = c.bucket(tx, bucketFakeIPDomain6)
	}
	from := current.AsSlice()
	to := reservedEnd.AsSlice()
	wrapped := bytes.Compare(to, from) <= 0
	var addresses, domains [][]byte
	cursor := bucket.Cursor()
	for key, value := cursor.Seek(from); key != nil; key, value = cursor.Next() {
		if !wrapped && bytes.Compare(key, to) > 0 {
			break
		}
		if len(key) == len(from) && !bytes.Equal(key, from) {
			addresses = append(addresses, bytes.Clone(key))
			domains = append(domains, bytes.Clone(value))
		}
	}
	if wrapped {
		for key, value := cursor.First(); key != nil && bytes.Compare(key, to) <= 0; key, value = cursor.Next() {
			if len(key) == len(from) {
				addresses = append(addresses, bytes.Clone(key))
				domains = append(domains, bytes.Clone(value))
			}
		}
	}
	for i, address := range addresses {
		err := bucket.Delete(address)
		if err != nil {
			return err
		}
		if domainBucket != nil && bytes.Equal(domainBucket.Get(domains[i]), address) {
			err = domainBucket.Delete(domains[i])
			if err != nil {
				return err
			}
		}
	}
	return nil
}

func (c *CacheFile) FakeIPStore(address netip.Addr, domain string) error {
	return c.fakeIPStoreWithGeneration(address, domain, nil)
}

func (c *CacheFile) fakeIPStoreWithGeneration(address netip.Addr, domain string, expectedGeneration *uint64) error {
	if expectedGeneration != nil && c.fakeIPGen.Load() != *expectedGeneration {
		return nil
	}
	return c.batch(func(tx *bbolt.Tx) error {
		if expectedGeneration != nil && c.fakeIPGen.Load() != *expectedGeneration {
			return nil
		}
		bucket, err := c.createBucket(tx, bucketFakeIP)
		if err != nil {
			return err
		}
		oldDomain := bytes.Clone(bucket.Get(address.AsSlice()))
		err = bucket.Put(address.AsSlice(), []byte(domain))
		if err != nil {
			return err
		}
		if address.Is4() {
			bucket, err = c.createBucket(tx, bucketFakeIPDomain4)
		} else {
			bucket, err = c.createBucket(tx, bucketFakeIPDomain6)
		}
		if err != nil {
			return err
		}
		if oldDomain != nil && bytes.Equal(bucket.Get(oldDomain), address.AsSlice()) {
			err = bucket.Delete(oldDomain)
			if err != nil {
				return err
			}
		}
		return bucket.Put([]byte(domain), address.AsSlice())
	})
}

func (c *CacheFile) FakeIPStoreAsync(address netip.Addr, domain string, logger logger.Logger) {
	c.saveFakeIPAccess.Lock()
	gen := c.fakeIPGen.Load()
	if oldDomain, loaded := c.saveDomain[address]; loaded {
		if address.Is4() {
			delete(c.saveAddress4, oldDomain)
		} else {
			delete(c.saveAddress6, oldDomain)
		}
	}
	c.saveDomain[address] = domain
	if address.Is4() {
		c.saveAddress4[domain] = address
	} else {
		c.saveAddress6[domain] = address
	}
	c.saveFakeIPAccess.Unlock()
	go func() {
		c.saveFakeIPWriteMu.Lock()
		c.saveFakeIPAccess.RLock()
		stillCurrent := c.fakeIPGen.Load() == gen && c.saveDomain[address] == domain
		c.saveFakeIPAccess.RUnlock()
		if stillCurrent {
			err := c.fakeIPStoreWithGeneration(address, domain, &gen)
			if err != nil {
				logger.Warn("save FakeIP cache: ", err)
			}
		}
		c.saveFakeIPWriteMu.Unlock()
		c.saveFakeIPAccess.Lock()
		if c.fakeIPGen.Load() == gen {
			if currentDomain, ok := c.saveDomain[address]; ok && currentDomain == domain {
				delete(c.saveDomain, address)
			}
			if address.Is4() {
				if currentAddr, ok := c.saveAddress4[domain]; ok && currentAddr == address {
					delete(c.saveAddress4, domain)
				}
			} else {
				if currentAddr, ok := c.saveAddress6[domain]; ok && currentAddr == address {
					delete(c.saveAddress6, domain)
				}
			}
		}
		c.saveFakeIPAccess.Unlock()
	}()
}

func (c *CacheFile) FakeIPLoad(address netip.Addr) (string, bool) {
	c.saveFakeIPAccess.RLock()
	cachedDomain, cached := c.saveDomain[address]
	c.saveFakeIPAccess.RUnlock()
	if cached {
		return cachedDomain, true
	}
	var domain string
	_ = c.view(func(tx *bbolt.Tx) error {
		bucket := c.bucket(tx, bucketFakeIP)
		if bucket == nil {
			return nil
		}
		domain = string(bucket.Get(address.AsSlice()))
		return nil
	})
	return domain, domain != ""
}

func (c *CacheFile) FakeIPLoadDomain(domain string, isIPv6 bool) (netip.Addr, bool) {
	var (
		cachedAddress netip.Addr
		cached        bool
	)
	c.saveFakeIPAccess.RLock()
	if !isIPv6 {
		cachedAddress, cached = c.saveAddress4[domain]
	} else {
		cachedAddress, cached = c.saveAddress6[domain]
	}
	c.saveFakeIPAccess.RUnlock()
	if cached {
		return cachedAddress, true
	}
	var address netip.Addr
	_ = c.view(func(tx *bbolt.Tx) error {
		var bucket *bbolt.Bucket
		if isIPv6 {
			bucket = c.bucket(tx, bucketFakeIPDomain6)
		} else {
			bucket = c.bucket(tx, bucketFakeIPDomain4)
		}
		if bucket == nil {
			return nil
		}
		address = M.AddrFromIP(bytes.Clone(bucket.Get([]byte(domain))))
		return nil
	})
	return address, address.IsValid()
}

func (c *CacheFile) FakeIPReset() error {
	c.saveFakeIPAccess.Lock()
	c.fakeIPGen.Add(1)
	clear(c.saveDomain)
	clear(c.saveAddress4)
	clear(c.saveAddress6)
	c.saveFakeIPAccess.Unlock()
	return c.batch(func(tx *bbolt.Tx) error {
		for _, bucketName := range [][]byte{bucketFakeIP, bucketFakeIPDomain4, bucketFakeIPDomain6} {
			err := c.deleteBucket(tx, bucketName)
			if err != nil {
				return err
			}
		}
		return nil
	})
}
