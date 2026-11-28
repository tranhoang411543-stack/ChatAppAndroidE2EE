import { Type } from "class-transformer";
import {
  ArrayMaxSize,
  IsArray,
  IsEmail,
  IsDefined,
  IsBoolean,
  IsInt,
  IsNotEmpty,
  IsOptional,
  IsString,
  IsUUID,
  Length,
  Matches,
  Max,
  MaxLength,
  Min,
  ValidateNested,
} from "class-validator";

export class DeviceRegistrationDto {
  @IsUUID()
  deviceId!: string;

  @IsString()
  @Length(1, 80)
  label!: string;

  @IsInt()
  @Min(1)
  @Max(1000000)
  keyVersion!: number;

  @IsString()
  @IsNotEmpty()
  @MaxLength(1024)
  agreementPublicKey!: string;

  @IsString()
  @IsNotEmpty()
  @MaxLength(1024)
  signingPublicKey!: string;

  @IsString()
  @IsNotEmpty()
  @MaxLength(1024)
  publicKeySignature!: string;

  @Matches(/^[A-Za-z0-9_-]{43}$/)
  fingerprint!: string;
}

export class RegisterDto {
  @IsEmail()
  @MaxLength(254)
  email!: string;

  @Matches(/^[A-Za-z0-9_]{3,32}$/)
  handle!: string;

  @IsString()
  @Length(1, 80)
  displayName!: string;

  @IsString()
  @Length(12, 128)
  password!: string;

  @ValidateNested()
  @Type(() => DeviceRegistrationDto)
  device!: DeviceRegistrationDto;
}

export class RegistrationStartDto {
  @IsEmail()
  @MaxLength(254)
  email!: string;

  @Matches(/^[A-Za-z0-9_]{3,32}$/)
  handle!: string;

  @IsString()
  @Length(1, 80)
  displayName!: string;

  @IsString()
  @Length(12, 128)
  password!: string;
}

export class RegistrationOtpDto {
  @IsUUID("4")
  registrationId!: string;

  @Matches(/^[0-9]{6}$/)
  code!: string;
}

export class RegistrationResendDto {
  @IsUUID("4")
  registrationId!: string;
}

export class RegistrationDeviceDto {
  @IsString()
  @Length(1, 512)
  setupToken!: string;

  @IsDefined()
  @ValidateNested()
  @Type(() => DeviceRegistrationDto)
  device!: DeviceRegistrationDto;
}

export class LoginDto {
  @IsString()
  @Length(1, 254)
  identifier!: string;

  @IsString()
  @Length(1, 128)
  password!: string;

  @IsUUID()
  deviceId!: string;

  @IsOptional()
  @ValidateNested()
  @Type(() => DeviceRegistrationDto)
  device?: DeviceRegistrationDto;

  @IsOptional()
  @Matches(/^[A-Za-z0-9_-]{43}$/)
  deviceProofNonce?: string;

  @IsOptional()
  @IsString()
  @Length(1, 512)
  @Matches(/^[A-Za-z0-9_-]+$/)
  deviceProofSignature?: string;
}

export class TotpSetupDto {
  @IsString()
  @Length(1, 128)
  currentPassword!: string;
}

export class AccountEcdhKeyDto {
  @IsString()
  @Length(80, 512)
  @Matches(/^[A-Za-z0-9_-]+$/)
  publicKey!: string;

  @IsInt()
  @Min(1)
  @Max(1000)
  keyVersion!: number;

  @IsString()
  @Length(80, 256)
  @Matches(/^[A-Za-z0-9_-]+$/)
  deviceSignature!: string;
}

export class DeviceSwitchReauthDto {
  @IsString()
  @Length(1, 128)
  currentPassword!: string;

  @IsUUID()
  targetDeviceId!: string;
}

export class DeviceSwitchQrChallengeDto {
  @IsUUID()
  challengeId!: string;
}

export class DeviceSwitchQrVerifyDto extends DeviceSwitchQrChallengeDto {
  @Matches(/^[0-9]{6}$/)
  code!: string;
}

export class DeviceSwitchQrRegisterDto extends DeviceSwitchQrChallengeDto {
  @Matches(/^[A-Za-z0-9_-]{43}$/)
  token!: string;
}

export class DeviceSwitchQrClaimDto {
  @Matches(/^[A-Za-z0-9_-]{43}$/)
  token!: string;
}

export class DeviceSwitchQrEnvelopeDto extends DeviceSwitchQrChallengeDto {
  @IsString()
  @Length(1, 4096)
  envelope!: string;
}

export class DeviceSwitchAccountKeyProofDto {
  @IsString()
  @Length(80, 256)
  @Matches(/^[A-Za-z0-9_-]+$/)
  signature!: string;
}

export class TotpCodeDto {
  @Matches(/^[0-9]{6}$/)
  code!: string;
}

export class TotpLoginVerifyDto {
  @Matches(/^[A-Za-z0-9_-]{43}$/)
  challengeToken!: string;

  @Matches(/^[0-9]{6}$/)
  code!: string;
}

export class TotpDisableDto {
  @IsString()
  @Length(1, 128)
  currentPassword!: string;

  @Matches(/^[0-9]{6}$/)
  code!: string;
}

export class DeviceSwitchHistoryProofDto {
  @IsUUID()
  conversationId!: string;

  @IsInt()
  @Min(0)
  @Max(Number.MAX_SAFE_INTEGER)
  downloadedMessageCount!: number;

  @IsInt()
  @Min(0)
  @Max(Number.MAX_SAFE_INTEGER)
  lastSequence!: number;

  @IsBoolean()
  historyComplete!: boolean;
}

export class DeviceSwitchCompleteDto {
  @IsArray()
  @ArrayMaxSize(500)
  @ValidateNested({ each: true })
  @Type(() => DeviceSwitchHistoryProofDto)
  history!: DeviceSwitchHistoryProofDto[];
}

export class EmailVerificationConfirmDto {
  @IsEmail()
  @MaxLength(254)
  email!: string;

  @Matches(/^[0-9]{6}$/)
  code!: string;
}

export class EmailVerificationResendDto {
  @IsEmail()
  @MaxLength(254)
  email!: string;
}

export class RefreshDto {
  @IsString()
  @Length(1, 256)
  refreshToken!: string;
}

export class PasswordResetRequestDto {
  @IsEmail()
  @MaxLength(254)
  email!: string;
}

export class PasswordResetVerifyDto {
  @IsEmail()
  @MaxLength(254)
  email!: string;

  @Matches(/^[0-9]{6}$/)
  code!: string;
}

export class PasswordResetConfirmDto {
  @IsEmail()
  @MaxLength(254)
  email!: string;

  @Matches(/^[0-9]{6}$/)
  code!: string;

  @IsString()
  @Length(12, 128)
  newPassword!: string;
}

export class ChangePasswordDto {
  @IsOptional()
  @IsUUID()
  challengeId?: string;

  // Accepted only to provide a clear upgrade error to older clients.
  @IsOptional()
  @IsString()
  @Length(1, 128)
  currentPassword?: string;

  @IsString()
  @Length(12, 128)
  newPassword!: string;
}

export class PasswordChangeChallengeDto {
  @IsUUID()
  challengeId!: string;
}

export class PasswordChangeVerifyDto extends PasswordChangeChallengeDto {
  @Matches(/^[0-9]{6}$/)
  code!: string;
}

export class PhoneVerificationRequestDto {
  @IsString()
  @Length(1, 40)
  phone!: string;
}

export class PhoneVerificationConfirmDto {
  @Matches(/^[0-9]{6}$/)
  code!: string;
}
