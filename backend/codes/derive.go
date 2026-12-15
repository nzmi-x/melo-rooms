package codes

import (
	"crypto/hmac"
	"crypto/sha256"
	"strconv"
)

// MaxDeriveAttempts bounds the collision retries of [DeriveFreeCode].
const MaxDeriveAttempts = 64

// DeriveCode is the permanent room code of [userId]: the first CodeLength
// bytes of HMAC-SHA256(secret, userId), each taken modulo len(Alphabet). With
// an empty secret the digest is SHA-256("melo-room:"+userId) instead, which
// anyone can compute; the server logs a warning when it runs that way.
func DeriveCode(secret, userId string) string {
	return DeriveCodeAttempt(secret, userId, 0)
}

// DeriveCodeAttempt is [DeriveCode] for retry [attempt]: attempt 0 hashes the
// userId alone, attempt n > 0 hashes userId + ":" + n.
func DeriveCodeAttempt(secret, userId string, attempt int) string {
	msg := userId
	if attempt > 0 {
		msg += ":" + strconv.Itoa(attempt)
	}
	var digest []byte
	if secret == "" {
		sum := sha256.Sum256([]byte("melo-room:" + msg))
		digest = sum[:]
	} else {
		mac := hmac.New(sha256.New, []byte(secret))
		mac.Write([]byte(msg))
		digest = mac.Sum(nil)
	}
	out := make([]byte, CodeLength)
	for i := 0; i < CodeLength; i++ {
		out[i] = Alphabet[int(digest[i])%len(Alphabet)]
	}
	return string(out)
}

// DeriveFreeCode walks the attempts of [DeriveCodeAttempt] until [taken]
// reports a code free. [taken] must say false for a code the same owner
// already holds, so an owner always lands on the same code. False when every
// attempt up to MaxDeriveAttempts is taken.
func DeriveFreeCode(secret, userId string, taken func(code string) bool) (string, bool) {
	for attempt := 0; attempt < MaxDeriveAttempts; attempt++ {
		code := DeriveCodeAttempt(secret, userId, attempt)
		if !taken(code) {
			return code, true
		}
	}
	return "", false
}
