package app.tunely.keyhan

/** A problem only the user can fix: trying again by itself won't help. */
class KeyhanException(message: String) : Exception(message)
