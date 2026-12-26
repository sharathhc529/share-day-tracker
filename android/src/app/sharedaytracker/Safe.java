package app.sharedaytracker;

import java.security.GeneralSecurityException;

/** Locks and unlocks small secrets. */
interface Safe {
  byte[] seal(byte[] plain) throws GeneralSecurityException;

  byte[] open(byte[] sealed) throws GeneralSecurityException;
}
