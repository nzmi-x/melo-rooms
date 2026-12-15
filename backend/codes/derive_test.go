package codes

import "testing"

func TestDeriveCodeIsStableAndValid(t *testing.T) {
	for _, secret := range []string{"", "s3cret"} {
		a := DeriveCode(secret, "user-1")
		if a != DeriveCode(secret, "user-1") {
			t.Fatalf("secret %q: derivation is not deterministic", secret)
		}
		if !IsValid(a) || len(a) != CodeLength {
			t.Fatalf("secret %q: %q is not a valid code", secret, a)
		}
		if Normalise(a) != a {
			t.Fatalf("secret %q: %q changes under Normalise", secret, a)
		}
		if a == DeriveCode(secret, "user-2") {
			t.Fatalf("secret %q: two users share a code", secret)
		}
	}
}

func TestDeriveCodeDependsOnSecret(t *testing.T) {
	a := DeriveCode("one", "user-1")
	b := DeriveCode("two", "user-1")
	c := DeriveCode("", "user-1")
	if a == b || a == c || b == c {
		t.Fatalf("codes do not depend on the secret: %s %s %s", a, b, c)
	}
}

func TestDeriveCodeAttemptZeroIsDeriveCode(t *testing.T) {
	if DeriveCodeAttempt("k", "u", 0) != DeriveCode("k", "u") {
		t.Fatal("attempt 0 must be the plain derivation")
	}
	if DeriveCodeAttempt("k", "u", 1) == DeriveCode("k", "u") {
		t.Fatal("attempt 1 must differ")
	}
}

func TestDeriveFreeCodeRetriesPastCollisions(t *testing.T) {
	first := DeriveCodeAttempt("k", "u", 0)
	second := DeriveCodeAttempt("k", "u", 1)
	third := DeriveCodeAttempt("k", "u", 2)
	taken := map[string]bool{first: true, second: true}
	got, ok := DeriveFreeCode("k", "u", func(c string) bool { return taken[c] })
	if !ok || got != third {
		t.Fatalf("got %q %v, want %q", got, ok, third)
	}
	// Free on the first attempt: the plain code.
	if got, _ := DeriveFreeCode("k", "u", func(string) bool { return false }); got != first {
		t.Fatalf("got %q, want %q", got, first)
	}
	if _, ok := DeriveFreeCode("k", "u", func(string) bool { return true }); ok {
		t.Fatal("everything taken must fail")
	}
}
